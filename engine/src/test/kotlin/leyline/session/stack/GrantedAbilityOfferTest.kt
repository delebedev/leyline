package leyline.session.stack

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeUnique
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import leyline.game.codes.DetailKeys
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.allGameObjects
import leyline.testkit.detailInt
import leyline.testkit.performAction
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

private const val LAND = "Stomping Ground"
private const val DAMAGE = "deals 1 damage to any target"
private const val TOKEN = "Create a tapped 4/4 green Troll Warrior"

private val PUZZLE =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=Go for the Throat
    humanbattlefield=Old-Growth Troll;Stomping Ground;Swamp;Swamp;Swamp;Koth of the Hammer|Counters:LOYALTY=8
    humanlibrary=Swamp;Swamp
    ailibrary=Island;Island
    """.trimIndent()

/** Koth's emblem and an Old-Growth Troll that came back as an Aura each give the land an activated ability. */
class GrantedAbilityOfferTest :
    SessionTest({
        session("a land with two granted abilities lists and names both", puzzle = PUZZLE, fullControl = true) {
            grantBoth()
            val offers = offers(LAND)
            val land = allMessages.allGameObjects().last { it.instanceId == human.battlefield.iid(LAND) }
            val rows = land.uniqueAbilitiesList.map { it.id to it.grpId }
            assertSoftly {
                offers shouldHaveSize 2
                offers.map { it.uniqueAbilityId }.shouldBeUnique()
                offers.map { it.uniqueAbilityId } shouldNotContain 0
                rows shouldContainAll offers.map { it.uniqueAbilityId to it.abilityGrpId }
                granted(DAMAGE).price() shouldBe 0
                granted(TOKEN).price() shouldBe 1
                allMessages.allGameObjects().last { it.instanceId == grantSource(granted(DAMAGE)) }.type shouldBe GameObjectType.Emblem
            }
        }

        session("the emblem's ability deals damage and leaves the land", puzzle = PUZZLE, fullControl = true) {
            grantBoth()
            submitAction(granted(DAMAGE).compactReply())
            selectTargets(listOf(OPPONENT_SEAT))
            resolveStack()
            assertSoftly {
                ai.life shouldBe 19
                human.battlefield.card(LAND).isTapped shouldBe true
                human.getCardsIn(ZoneType.Battlefield).count { it.name == "Swamp" && it.isTapped } shouldBe 2
                human.getCardsIn(ZoneType.Battlefield).filter { it.isToken } shouldHaveSize 0
            }
        }

        session("the Troll's ability costs one mana and the land, and makes the token", puzzle = PUZZLE, fullControl = true) {
            grantBoth()
            submitAction(granted(TOKEN).compactReply())
            resolveStack()
            val token = human.getCardsIn(ZoneType.Battlefield).single { it.isToken }
            assertSoftly {
                token.netPower shouldBe 4
                token.isTapped shouldBe true
                ai.life shouldBe 20
                human.getCardsIn(ZoneType.Battlefield).firstOrNull { it.name == LAND }.shouldBeNull()
                human.getCardsIn(ZoneType.Battlefield).count { it.name == "Swamp" && it.isTapped } shouldBe 3
            }
        }

        session(
            "an ability granted by a plain effect is named after the card that made the effect",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Go for the Throat
                humanbattlefield=Bronzehide Lion;Grizzly Bears;Swamp;Swamp;Forest;Plains
                humanlibrary=Swamp;Swamp
                ailibrary=Island;Island
                """.trimIndent(),
            fullControl = true,
        ) {
            kill("Bronzehide Lion")
            val offer = offers("Bronzehide Lion").single()
            assertSoftly {
                offer.uniqueAbilityId shouldNotBe 0
                bridge.cardRepository
                    .findAbilityLocalization(offer.abilityGrpId)
                    ?.text
                    .orEmpty() shouldContain "Enchanted creature gains indestructible"
                grantSource(offer) shouldBe human.battlefield.iid("Bronzehide Lion")
            }
            submitAction(offer.compactReply())
            resolveStack()
            human.battlefield.card("Grizzly Bears").hasKeyword("Indestructible") shouldBe true
        }

        session("a reply that names neither ability activates nothing", puzzle = PUZZLE, fullControl = true) {
            grantBoth()
            val pending = bridge.actionBridge(seatId).getPending()?.actionId
            val unnamed =
                granted(DAMAGE)
                    .compactReply()
                    .toBuilder()
                    .clearAbilityGrpId()
                    .clearUniqueAbilityId()
                    .build()
            send(submitWithGsId(performAction(unnamed)))
            drainSink()
            assertSoftly {
                bridge.actionBridge(seatId).getPending()?.actionId shouldBe pending
                human.battlefield.card(LAND).isTapped shouldBe false
                game().stack.isEmpty shouldBe true
            }
        }
    })

private fun MatchFlowHarness.grantBoth() {
    submitAction(offers("Koth of the Hammer").last())
    resolveStack()
    kill("Old-Growth Troll")
}

private fun MatchFlowHarness.kill(creature: String) {
    val target = human.battlefield.iid(creature)
    castSpellByName("Go for the Throat")
    selectTargets(listOf(target))
    resolveStack()
}

/** Abilities are on Forge's stack but not in its stack zone, which is all that passUntilResolved reads. */
private fun MatchFlowHarness.resolveStack() {
    passUntil(maxPasses = 6) { game().stack.isEmpty }.shouldBeTrue()
}

/** The object that the last grant row for [offer]'s ability names as its source. */
private fun MatchFlowHarness.grantSource(offer: Action): Int {
    val row =
        allMessages
            .flatMap { it.gameStateMessage.persistentAnnotationsList }
            .last { AnnotationType.AddAbility_af5a in it.typeList && it.detailInt(DetailKeys.GRPID) == offer.abilityGrpId }
    row.detailInt(DetailKeys.ORIGINAL_ABILITY_OBJECT_ZCID) shouldBe row.affectorId
    return row.affectorId
}

private fun MatchFlowHarness.offers(card: String): List<Action> {
    val iid = human.battlefield.iid(card)
    return allMessages
        .last { it.hasActionsAvailableReq() }
        .actionsAvailableReq.actionsList
        .filter { it.actionType == ActionType.Activate_add3 && it.instanceId == iid }
}

private fun MatchFlowHarness.granted(text: String): Action =
    offers(LAND).single {
        bridge.cardRepository
            .findAbilityLocalization(it.abilityGrpId)
            ?.text
            .orEmpty()
            .contains(text)
    }

private fun Action.price(): Int = manaCostList.sumOf { it.count }

private fun Action.compactReply(): Action = toBuilder().clearManaCost().clearAutoTapSolution().build()

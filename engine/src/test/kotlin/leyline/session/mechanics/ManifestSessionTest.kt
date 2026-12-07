package leyline.session.mechanics

import forge.game.card.Card
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.data.KeywordAbilityIds
import leyline.testkit.SessionTest
import leyline.testkit.haveManaCost
import leyline.testkit.performAction
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType

private fun soulSummonsPuzzle(
    library: String,
    lands: String,
) = """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Soul Summons
    humanbattlefield=$lands
    humanlibrary=$library;Plains;Plains
    ailibrary=Forest;Forest;Forest;Forest
    """.trimIndent()

/** Casts Soul Summons and returns the face-down card it manifested. */
private fun MatchFlowHarness.manifestTopCard(): Card {
    castSpellByName("Soul Summons") shouldBe true
    passUntilResolved()
    return human.getZone(ZoneType.Battlefield).cards.single { it.isFaceDown }
}

private fun MatchFlowHarness.turnUpOffers(instanceId: Int): List<Action> =
    allMessages
        .last { it.hasActionsAvailableReq() }
        .actionsAvailableReq.actionsList
        .filter { it.actionType == ActionType.SpecialTurnFaceUp_add3 && it.instanceId == instanceId }

private fun MatchFlowHarness.untappedLands(): Int =
    human
        .getZone(ZoneType.Battlefield)
        .cards
        .count { it.isLand && !it.isTapped }

class ManifestSessionTest :
    SessionTest({
        // protocol: Special_TurnFaceUp.offer
        session(
            "manifested creature card turns face up for its mana cost",
            puzzle = soulSummonsPuzzle("Centaur Courser", lands = "Plains;Forest;Forest;Forest;Forest"),
            turns = 4,
        ) {
            val manifested = manifestTopCard()
            val iid = bridge.instanceId(manifested)
            val turnUp = turnUpOffers(iid).single()

            assertSoftly {
                turnUp.alternativeGrpId shouldBe KeywordAbilityIds.MANIFEST_DREAD
                turnUp should haveManaCost(generic = 2, green = 1)
            }

            send(submitWithGsId(performAction(turnUp)))
            drainSink()

            assertSoftly {
                manifested.isFaceDown shouldBe false
                manifested.name shouldBe "Centaur Courser"
                manifested.netPower shouldBe 3
                bridge.instanceId(manifested) shouldBe iid
            }
        }

        session(
            "manifested card with morph offers its mana cost and its morph cost, and turns up for the morph cost",
            puzzle = soulSummonsPuzzle("Blistering Firecat", lands = "Plains;Mountain;Mountain;Mountain;Mountain;Mountain"),
            turns = 4,
        ) {
            val manifested = manifestTopCard()
            val iid = bridge.instanceId(manifested)
            val offers = turnUpOffers(iid)
            val morph = offers.single { it.alternativeGrpId != KeywordAbilityIds.MANIFEST_DREAD }
            val manaCost = offers.single { it.alternativeGrpId == KeywordAbilityIds.MANIFEST_DREAD }

            assertSoftly {
                offers.map { it.alternativeGrpId }.distinct().size shouldBe 2
                morph.alternativeGrpId shouldNotBe 0
                bridge.cardRepository.findAbilityInfo(morph.alternativeGrpId)?.baseId shouldBe KeywordAbilityIds.MORPH
                morph should haveManaCost(red = 2)
                manaCost should haveManaCost(generic = 1, red = 3)
            }

            val untappedBefore = untappedLands()
            send(submitWithGsId(performAction(morph)))
            drainSink()

            assertSoftly {
                manifested.isFaceDown shouldBe false
                manifested.name shouldBe "Blistering Firecat"
                withClue("only the morph cost {R}{R} was paid") { untappedBefore - untappedLands() shouldBe 2 }
            }
        }

        session(
            "manifested noncreature card without morph has no turn-face-up action",
            puzzle = soulSummonsPuzzle("Island", lands = "Plains;Plains"),
            turns = 4,
        ) {
            val manifested = manifestTopCard()
            turnUpOffers(bridge.instanceId(manifested)).shouldBeEmpty()
        }
    })

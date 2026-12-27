package leyline.mechanics.adventure

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.battlefield
import leyline.testkit.shouldHaveNoLostPlays
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

private const val GIANT = "Bonecrusher Giant"

private fun puzzle(
    hand: String = "",
    battlefield: String,
    library: String = "Mountain;Mountain;Mountain",
    graveyard: String = "",
): String =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=$hand
    humanbattlefield=$battlefield
    humanlibrary=$library
    humangraveyard=$graveyard
    aibattlefield=Grizzly Bears
    ailibrary=Island;Island;Island
    """.trimIndent()

private const val MOUNTAINS = "Mountain;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain"

/** Light Up the Stage exiles the Giant with a permission to cast it from exile. */
private val exilePuzzle =
    puzzle(hand = "Light Up the Stage", battlefield = MOUNTAINS, library = "$GIANT;Mountain;Mountain;Mountain")

/** Ark of Hunger mills the Giant with a permission to cast it from the graveyard. */
private val graveyardPuzzle =
    puzzle(battlefield = "Ark of Hunger;$MOUNTAINS", library = "$GIANT;Mountain;Mountain;Mountain")

/** Bolas's Citadel lets the Giant on top of the library be cast for life. */
private val libraryPuzzle =
    puzzle(battlefield = "Bolas's Citadel;Mountain;Mountain;Mountain", library = "$GIANT;Mountain;Mountain;Mountain")

/**
 * An Adventure card cast from exile, the graveyard or the library under another
 * card's permission offers each castable face, as the hand does.
 */
class AdventureZoneCastTest :
    SessionTest({
        fun MatchFlowHarness.offersFor(zone: ZoneType): List<Action> {
            val iid = instanceIdOf(GIANT, zone = zone)
            return allMessages
                .last { it.hasActionsAvailableReq() }
                .actionsAvailableReq.actionsList
                .filter { it.instanceId == iid }
        }

        fun Action.cost(color: ManaColor): Int = manaCostList.filter { it.colorList.contains(color) }.sumOf { it.count }

        fun MatchFlowHarness.shouldOfferBothFaces(
            zone: ZoneType,
            paysMana: Boolean = true,
        ) {
            bridge.offerDiffDiagnostics.snapshot().shouldHaveNoLostPlays()
            val offers = offersFor(zone)
            val creature = offers.single { it.actionType == ActionType.Cast }
            val adventure = offers.single { it.actionType == ActionType.CastAdventure }
            // protocol: CastAdventure.parent-instance, CastAdventure.face-cost
            assertSoftly {
                adventure.alternativeGrpId shouldBe 0
                if (paysMana) {
                    creature.cost(ManaColor.Generic) shouldBe 2
                    creature.cost(ManaColor.Red_afc9) shouldBe 1
                    adventure.cost(ManaColor.Generic) shouldBe 1
                    adventure.cost(ManaColor.Red_afc9) shouldBe 1
                } else {
                    // A life-paid cast shows no mana cost on either face.
                    creature.manaCostList.sumOf { it.count } shouldBe 0
                    adventure.manaCostList.sumOf { it.count } shouldBe 0
                }
            }
        }

        fun MatchFlowHarness.castStompAtBears(zone: ZoneType) {
            submitAction(offersFor(zone).single { it.actionType == ActionType.CastAdventure })
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            passUntilResolved(maxPasses = 20)
            assertSoftly {
                ai.graveyard.card("Grizzly Bears").name shouldBe "Grizzly Bears"
                human.exile.card(GIANT).isOnAdventure shouldBe true
            }
            castSpellByName(GIANT, ZoneType.Exile).shouldBeTrue()
            passUntilResolved(maxPasses = 20)
        }

        session("an Adventure card exiled with a permission to cast it offers both faces", puzzle = exilePuzzle, offerDiff = true) {
            castSpellByName("Light Up the Stage").shouldBeTrue()
            passUntilResolved(maxPasses = 20)
            shouldOfferBothFaces(ZoneType.Exile)
            castStompAtBears(ZoneType.Exile)
            human.battlefield.card(GIANT).name shouldBe GIANT
        }

        session("an Adventure card milled with a permission to cast it offers both faces", puzzle = graveyardPuzzle, offerDiff = true) {
            activateAbility("Ark of Hunger").shouldBeTrue()
            passUntilResolved(maxPasses = 20)
            shouldOfferBothFaces(ZoneType.Graveyard)
            castStompAtBears(ZoneType.Graveyard)
            human.battlefield.card(GIANT).name shouldBe GIANT
        }

        session(
            "a graveyard Adventure offers the source and ability of its exact zone permission",
            puzzle = puzzle(battlefield = "Kess, Dissident Mage;$MOUNTAINS", graveyard = GIANT),
            offerDiff = true,
        ) {
            val offer = offersFor(ZoneType.Graveyard).single { it.actionType == ActionType.CastAdventure }
            val cards = bridge.cardRepository
            val kessGrpId = checkNotNull(cards.findGrpIdByName("Kess, Dissident Mage"))
            val permission =
                checkNotNull(cards.findByGrpId(kessGrpId)).abilityIds.map { it.first }.single {
                    cards.findAbilityLocalization(it)?.text?.startsWith("During each of your turns") == true
                }
            // protocol: CastAdventure.permission-pair
            assertSoftly {
                offer.sourceId shouldBe human.battlefield.iid("Kess, Dissident Mage")
                offer.abilityGrpId shouldBe permission
                offer.alternativeGrpId shouldBe 0
                offer.manaCostList.sumOf { it.count } shouldBe 2
            }
            submitAction(offer)
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            passUntilResolved()
            // Both Kess and Adventure can replace the move from the stack. Apply Adventuring.
            val replacement = lastSelectNReq()
            val labels = replacement.prompt.parametersList.map { it.stringValue }
            val adventure = labels.indices.single { labels[it].endsWith(" - Adventure") }
            respondToSelectN(listOf(replacement.getIds(adventure)))
            passUntilResolved()
            assertSoftly {
                ai.graveyard.card("Grizzly Bears").name shouldBe "Grizzly Bears"
                human.exile.card(GIANT).isOnAdventure shouldBe true
                human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped } shouldBe 2
            }
        }

        session(
            "an Adventure card on top of the library under Bolas's Citadel offers both faces",
            puzzle = libraryPuzzle,
            offerDiff = true,
        ) {
            // Bolas's Citadel replaces the mana cost with life.
            shouldOfferBothFaces(ZoneType.Library, paysMana = false)
            castStompAtBears(ZoneType.Library)
            human.battlefield.card(GIANT).name shouldBe GIANT
            human.life shouldBe 18
        }
    })

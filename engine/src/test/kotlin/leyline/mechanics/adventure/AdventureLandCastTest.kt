package leyline.mechanics.adventure

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.haveManaCost
import leyline.testkit.shouldHaveNoLostPlays
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq

private const val MIDGAR = "Midgar, City of Mako"
private const val LINDBLUM = "Lindblum, Industrial Regency"

private fun board(
    hand: String,
    battlefield: String,
    graveyard: String = "",
): String =
    """
    [metadata]
    Name:Adventure land
    Goal:Survive
    Turns:5
    Difficulty:Easy
    Description:A land whose other half is an Adventure

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=$hand
    humanbattlefield=$battlefield
    humangraveyard=$graveyard
    humanlibrary=Island;Island;Island;Island;Island;Island
    ailibrary=Forest;Forest;Forest;Forest;Forest;Forest
    """.trimIndent()

private fun lands(
    name: String,
    count: Int,
): String = List(count) { name }.joinToString(";")

/** A land with an Adventure half is played as a land or cast as its Adventure, each by its own action. */
class AdventureLandCastTest :
    SessionTest({

        fun MatchFlowHarness.lastActions(): ActionsAvailableReq = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq

        fun MatchFlowHarness.offersFor(
            card: String,
            zone: ZoneType = ZoneType.Hand,
        ): List<Action> {
            val iid = instanceIdOf(card, zone = zone)
            return lastActions().actionsList.filter { it.instanceId == iid }
        }

        fun List<Action>.ofType(type: ActionType): Action = single { it.actionType == type }

        fun MatchFlowHarness.shouldHaveCleanOffers() = bridge.offerDiffDiagnostics.snapshot().shouldHaveNoLostPlays()

        session(
            "Midgar is cast as Reactor Raid, exiled, then played as a land from exile",
            board(hand = MIDGAR, battlefield = lands("Swamp", 3)),
            offerDiff = true,
        ) {
            val offers = offersFor(MIDGAR)
            assertSoftly {
                // The land half is never offered as a spell.
                offers.map { it.actionType } shouldContainExactlyInAnyOrder listOf(ActionType.Play_add3, ActionType.CastAdventure)
                // protocol: CastAdventure.parent-instance, CastAdventure.face-cost
                offers.ofType(ActionType.CastAdventure) should haveManaCost(generic = 2, black = 1)
                shouldHaveCleanOffers()
            }

            submitAction(offers.ofType(ActionType.CastAdventure))
            passUntilResolved()
            assertSoftly {
                human.exile.card(MIDGAR).isOnAdventure shouldBe true
                human.getZone(ZoneType.Battlefield).cards.none { it.name == MIDGAR } shouldBe true
            }

            val fromExile = offersFor(MIDGAR, ZoneType.Exile)
            fromExile.map { it.actionType } shouldBe listOf(ActionType.Play_add3)
            submitAction(fromExile.single())
            human.battlefield.card(MIDGAR).isLand shouldBe true
            shouldHaveCleanOffers()
        }

        session(
            "Midgar played as a land from hand enters the battlefield",
            board(hand = MIDGAR, battlefield = lands("Swamp", 3)),
            offerDiff = true,
        ) {
            submitAction(offersFor(MIDGAR).ofType(ActionType.Play_add3))
            assertSoftly {
                human.battlefield.card(MIDGAR).isLand shouldBe true
                game().stack.isEmpty shouldBe true
            }
            shouldHaveCleanOffers()
        }

        session(
            "Reactor Raid is still offered after the land for the turn",
            board(hand = "$MIDGAR;Swamp", battlefield = lands("Swamp", 3)),
            offerDiff = true,
        ) {
            playLand("Swamp").shouldBeTrue()
            assertSoftly {
                offersFor(MIDGAR).map { it.actionType } shouldBe listOf(ActionType.CastAdventure)
                shouldHaveCleanOffers()
            }
            submitAction(offersFor(MIDGAR).single())
            passUntilResolved()
            human.exile.card(MIDGAR).isOnAdventure shouldBe true
        }

        session(
            "without mana for Reactor Raid only the land is playable",
            board(hand = MIDGAR, battlefield = lands("Swamp", 2)),
            offerDiff = true,
        ) {
            assertSoftly {
                offersFor(MIDGAR).map { it.actionType } shouldBe listOf(ActionType.Play_add3)
                lastActions()
                    .inactiveActionsList
                    .filter { it.instanceId == human.hand.iid(MIDGAR) }
                    .map { it.actionType } shouldBe listOf(ActionType.CastAdventure)
                shouldHaveCleanOffers()
            }
        }

        session(
            "priority stops on the opponent's turn for Mage Siege, which resolves there",
            board(hand = LINDBLUM, battlefield = lands("Mountain", 3)),
            offerDiff = true,
        ) {
            passUntil(maxPasses = 12) {
                isAiTurn() && offersFor(LINDBLUM).any { it.actionType == ActionType.CastAdventure }
            }.shouldBeTrue()
            offersFor(LINDBLUM).map { it.actionType } shouldBe listOf(ActionType.CastAdventure)
            val opponentTurn = turn()
            submitAction(offersFor(LINDBLUM).single())
            passUntilResolved()
            assertSoftly {
                human.exile.card(LINDBLUM).isOnAdventure shouldBe true
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single { it.isToken }
                    .turnInZone shouldBe opponentTurn
            }
            shouldHaveCleanOffers()
        }

        session(
            "Reactor Raid, a sorcery, is not offered on the opponent's turn",
            board(hand = "$MIDGAR;Opt", battlefield = "Island;Swamp;Swamp"),
            offerDiff = true,
        ) {
            // Opt gives the window a reason to stop.
            passUntil(maxPasses = 12) { isAiTurn() && offersFor("Opt").isNotEmpty() }.shouldBeTrue()
            offersFor(MIDGAR).shouldBeEmpty()
        }

        for ((card, land, count) in listOf(
            Triple("Ishgard, the Holy See", "Plains", 5),
            Triple("Zanarkand, Ancient Metropolis", "Forest", 6),
            Triple("Jidoor, Aristocratic Capital", "Island", 6),
        )) {
            session(
                "$card is cast as its Adventure from hand and exiled",
                board(hand = card, battlefield = lands(land, count), graveyard = "Sol Ring"),
                offerDiff = true,
            ) {
                offersFor(card).map { it.actionType } shouldContainExactlyInAnyOrder
                    listOf(ActionType.Play_add3, ActionType.CastAdventure)
                submitAction(offersFor(card).ofType(ActionType.CastAdventure))
                when (card) {
                    "Ishgard, the Holy See" -> selectTargets(listOf(human.graveyard.iid("Sol Ring")))
                    "Jidoor, Aristocratic Capital" -> selectTargets(listOf(2))
                }
                passUntilResolved()
                withClue("exiled on an adventure") { human.exile.card(card).isOnAdventure shouldBe true }
                offersFor(card, ZoneType.Exile).map { it.actionType } shouldBe listOf(ActionType.Play_add3)
                shouldHaveCleanOffers()
            }
        }
    })

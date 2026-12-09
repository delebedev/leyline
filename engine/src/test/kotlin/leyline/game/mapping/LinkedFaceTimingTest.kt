package leyline.game.mapping

import forge.card.CardStateName
import forge.game.phase.PhaseType
import forge.game.zone.ZoneType
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import leyline.bridge.getAllCastableAbilities
import leyline.game.snapshot.SnapshotCapture
import leyline.testkit.BoardTest
import leyline.testkit.humanPlayer
import wotc.mtgo.gre.external.messaging.Messages.ActionType

/**
 * A card's other face is cast with that face's timing, not the timing of the face the card shows
 * in hand. On the opponent's turn an instant omen, Adventure, back face or split half of a card is
 * offered; a sorcery one is not.
 */
class LinkedFaceTimingTest :
    BoardTest({

        /** Action types offered on the opponent's main phase for [cardName] in the human's hand. */
        fun opponentTurnOffers(
            cardName: String,
            lands: List<String>,
        ): Set<ActionType> {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    lands.forEach { addCard(it, human, ZoneType.Battlefield) }
                    addCard(cardName, human, ZoneType.Hand)
                    addCard("Opt", human, ZoneType.Hand)
                }
            val human = game.humanPlayer
            val ai = human.opponents.first()
            game.phaseHandler.devModeSet(PhaseType.MAIN1, ai)
            val snap = SnapshotCapture.run(game, b, "test", 0)
            val actions = ActionMapper.buildProjectionFromSnapshot(1, snap, b).actions.actionsList
            val iidOf = { name: String -> b.instanceId(human.getZone(ZoneType.Hand).cards.first { it.name == name }) }
            withClue("Opt is offered in the same window") {
                actions.any { it.actionType == ActionType.Cast && it.instanceId == iidOf("Opt") } shouldBe true
            }
            return actions.filter { it.instanceId == iidOf(cardName) }.map { it.actionType }.toSet()
        }

        test("instant omen face is offered on the opponent's turn") {
            val offers = opponentTurnOffers("Dirgur Island Dragon", List(2) { "Island" })
            (ActionType.CastOmen in offers) shouldBe true
            (ActionType.Cast in offers) shouldBe false
        }

        test("sorcery omen face is not offered on the opponent's turn") {
            val offers = opponentTurnOffers("Riling Dawnbreaker", List(2) { "Plains" } + "Island")
            (ActionType.CastOmen in offers) shouldBe false
        }

        test("instant Adventure is offered on the opponent's turn") {
            val offers = opponentTurnOffers("Bonecrusher Giant", listOf("Mountain", "Mountain", "Island"))
            (ActionType.CastAdventure in offers) shouldBe true
            (ActionType.Cast in offers) shouldBe false
        }

        test("instant back face of a modal double-faced creature is offered on the opponent's turn") {
            val offers = opponentTurnOffers("Flamescroll Celebrant", listOf("Plains", "Plains", "Island"))
            (ActionType.CastMdfc in offers) shouldBe true
            (ActionType.Cast in offers) shouldBe false
        }

        test("only the instant half of a split card is castable on the opponent's turn") {
            // Split halves ride Cast with the half's grpId, which the board catalog does not carry,
            // so the castable abilities behind those offers are checked.
            val (_, game, _) =
                startWithBoard { _, human, _ ->
                    listOf("Forest", "Island", "Island").forEach { addCard(it, human, ZoneType.Battlefield) }
                    addCard("Incubation // Incongruity", human, ZoneType.Hand)
                }
            val human = game.humanPlayer
            game.phaseHandler.devModeSet(PhaseType.MAIN1, human.opponents.first())
            val card = human.getZone(ZoneType.Hand).cards.single()
            getAllCastableAbilities(card, human).map { it.cardStateName }.toSet() shouldBe setOf(CardStateName.RightSplit)
        }
    })

package leyline.session.turns

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

class TurnStartAnnouncementTest :
    SessionTest({
        /** The phase, turn-start and move rows of a frame, in order. */
        fun GameStateMessage.turnRows(): List<String> =
            annotationsList.mapNotNull { row ->
                when (row.typeList.single()) {
                    AnnotationType.PhaseOrStepModified ->
                        "step ${row.detailInt(DetailKeys.PHASE)}/${row.detailInt(DetailKeys.STEP)} seat ${row.affectedIdsList.single()}"
                    AnnotationType.NewTurnStarted -> "turn ${row.affectorId} -> ${row.affectedIdsList.single()}"
                    AnnotationType.TappedUntappedPermanent -> "untap"
                    AnnotationType.ZoneTransfer_af5a -> "move"
                    else -> null
                }
            }

        session(
            "each turn is announced once, for either seat, between its beginning-phase and untap rows",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Mountain
                humanlibrary=Mountain;Mountain;Mountain;Mountain
                aibattlefield=Forest
                ailibrary=Forest;Forest;Forest;Forest
                """,
            turns = 5,
        ) {
            human
                .getZone(ZoneType.Battlefield)
                .cards
                .single()
                .setTapped(true)
            val start = messageSnapshot()
            // The puzzle opens on turn 3, so this crosses into the opponent's turn and back.
            passUntilTurn(5, maxPasses = 80)
            passUntil(maxPasses = 10) { phase() == "MAIN1" }.shouldBeTrue()

            val announcements =
                messagesSince(start)
                    .gameStateMessages()
                    .filter { gsm -> gsm.annotationsList.any { AnnotationType.NewTurnStarted in it.typeList } }
            announcements.map { it.turnInfo.turnNumber } shouldBe listOf(4, 5)
            assertSoftly {
                for (gsm in announcements) {
                    val seat = gsm.turnInfo.activePlayer
                    val rows = gsm.turnRows()
                    withClue("turn ${gsm.turnInfo.turnNumber}: $rows") {
                        // protocol: PhaseOrStepModified.step-order
                        val turnAt = rows.indexOf("turn $seat -> $seat")
                        rows.subList(turnAt - 1, turnAt + 2) shouldBe
                            listOf("step 1/0 seat 0", "turn $seat -> $seat", "step 1/1 seat $seat")
                        rows.take(turnAt).none { it == "untap" || it == "move" }.shouldBeTrue()
                    }
                }
                announcements.map { it.turnInfo.activePlayer } shouldBe listOf(2, 1)
                announcements.last().turnRows() shouldBe
                    listOf("step 1/0 seat 0", "turn 1 -> 1", "step 1/1 seat 1", "untap", "step 1/2 seat 1")
            }
        }
    })

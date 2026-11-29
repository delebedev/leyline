package leyline.game.mapping

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.game.event.FrameEventLog
import leyline.game.snapshot.SnapshotCapture
import leyline.game.state.AbilityExhaustionFacts
import leyline.testkit.BoardTest
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import leyline.testkit.StateMapperShell as StateMapper

class LinkedFaceCompanionProjectorTest :
    BoardTest({
        test("a linked-face card moved from a hand into a library shows its identity only to its owner") {
            val board =
                startWithBoard { _, _, ai ->
                    addCard("Bonecrusher Giant", ai, ZoneType.Hand)
                }
            val giant =
                board.ai
                    .getZone(ZoneType.Hand)
                    .cards
                    .single()
            val prev = SnapshotCapture.run(board.game, board.bridge, "test", 1)
            board.game.action.moveToLibrary(giant, 0, null, null)
            val cur = SnapshotCapture.run(board.game, board.bridge, "test", 2)

            fun libraryObjects(viewingSeatId: Int) =
                StateMapper
                    .buildDiff(
                        prev,
                        cur,
                        FrameEventLog.EMPTY,
                        2,
                        "test",
                        board.bridge,
                        viewingSeatId = viewingSeatId,
                        effectFacts = board.bridge.materializeEffectProjectionFacts(),
                        abilityExhaustionFacts = AbilityExhaustionFacts(),
                    ).gsm.gameObjectsList
                    .filter { it.zoneId == ZoneIds.P2_LIBRARY && it.grpId != 0 }

            val owner = libraryObjects(viewingSeatId = 2)
            assertSoftly {
                libraryObjects(viewingSeatId = 1).shouldBeEmpty()
                owner.map { it.visibility }.toSet() shouldBe setOf(Visibility.Private)
                owner.all { it.viewersList == listOf(2) } shouldBe true
            }
        }
    })

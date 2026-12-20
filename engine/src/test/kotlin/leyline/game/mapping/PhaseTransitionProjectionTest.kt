package leyline.game.mapping

import forge.game.phase.PhaseType
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.types.SeatId
import leyline.game.event.FrameEventLog
import leyline.game.event.GameEvent
import leyline.game.snapshot.GsmSnapshot
import leyline.game.snapshot.PhaseSnapshot
import leyline.game.state.ProjectionState
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/** The [ProjectionSupplement.PhaseTransition] step row, against the viewer's previous frame. */
class PhaseTransitionProjectionTest :
    FunSpec({
        tags(UnitTag)

        test("phase transition announces a step once per entry") {
            // protocol: PhaseOrStepModified.one-row-per-step
            fun stepRows(
                previousStep: PhaseType,
                events: List<GameEvent> = emptyList(),
            ) = StateProjectionCompiler
                .compileOneViewer(
                    compilerEnvironment(),
                    compilerInput(
                        GsmSnapshot.forTest(
                            gameStateId = 2,
                            phase = PhaseSnapshot(3, SeatId(1), SeatId(2), PhaseType.COMBAT_DECLARE_BLOCKERS),
                        ),
                        previousSnapshot =
                            GsmSnapshot.forTest(
                                gameStateId = 1,
                                phase = PhaseSnapshot(3, SeatId(1), SeatId(1), previousStep),
                            ),
                        events = FrameEventLog(events),
                    ),
                    ProjectionState.initial(),
                    ViewerProjectionIntent.of(listOf(ProjectionSupplement.PhaseTransition)),
                ).gsm.annotationsList
                .filter { AnnotationType.PhaseOrStepModified in it.typeList }

            assertSoftly {
                stepRows(previousStep = PhaseType.COMBAT_DECLARE_BLOCKERS).size shouldBe 0
                stepRows(previousStep = PhaseType.COMBAT_DECLARE_ATTACKERS).size shouldBe 1
                stepRows(
                    previousStep = PhaseType.COMBAT_DECLARE_ATTACKERS,
                    events =
                        listOf(
                            GameEvent.PhaseChanged(
                                SeatId(1),
                                PlayerMapper.mapPhase(PhaseType.COMBAT_DECLARE_BLOCKERS).number,
                                PlayerMapper.mapStep(PhaseType.COMBAT_DECLARE_BLOCKERS).number,
                            ),
                        ),
                ).size shouldBe 1
            }
        }
    })

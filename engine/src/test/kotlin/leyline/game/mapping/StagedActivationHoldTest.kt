package leyline.game.mapping

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.bootstrap.ForgeCatalog
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.snapshot.CardSnapshot
import leyline.game.snapshot.GsmSnapshot
import leyline.game.snapshot.ZoneSnapshot
import leyline.game.state.PendingSubmittedTargets
import leyline.game.state.ProjectionState
import leyline.game.state.ProjectionViewerRole
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/** An activation its mode request stages is held until Forge admits or abandons it. */
class StagedActivationHoldTest :
    FunSpec({
        tags(UnitTag)

        beforeSpec { ForgeCatalog.initializeLocalization() }

        test("an activation staged by its mode request is held in the player's cursor only") {
            val source = ForgeCardId(10)
            val snapshot =
                GsmSnapshot.forTest(
                    objects = mapOf(source to CardSnapshot(source, "Modal Source", 9001, SeatId(1), SeatId(1))),
                    zones = mapOf(ZoneIds.STACK to ZoneSnapshot(ZoneIds.STACK, ZoneType.Stack, null, Visibility.Public, emptyList())),
                )
            val input = compilerInput(snapshot)
            val intent =
                ViewerProjectionIntent.of(
                    listOf(
                        ProjectionSupplement.PreStackAbility(
                            9,
                            source,
                            9002,
                            9001,
                            SeatId(1),
                            SeatId(1),
                            emptyList(),
                            holdUntilAdmitted = true,
                        ),
                    ),
                )
            val result =
                StateProjectionCompiler.compileViewers(
                    compilerEnvironment(),
                    ProjectionState.initial(),
                    listOf(
                        StateProjectionCompiler.ViewerInput(input, intent),
                        StateProjectionCompiler.ViewerInput(input.copy(viewingSeatId = 2), intent, role = ProjectionViewerRole.Observer),
                    ),
                )
            val next = result.transition.nextState
            val staged = next.identities.forgeIdToInstanceId.getValue(FrameIdResolver.triggerStackAbilityForgeId(9))

            next.viewerCursors.getValue(SeatId(1)).pendingSubmittedTargets shouldBe
                PendingSubmittedTargets(staged, SeatId(1), version = 1, targetsSubmitted = false)
            next.viewerCursors.getValue(SeatId(2)).pendingSubmittedTargets shouldBe null
        }
    })

package leyline.game.mapping

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.UnitTag
import leyline.bridge.bootstrap.ForgeCatalog
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.bridge.types.StackAbilityKey
import leyline.game.snapshot.CardSnapshot
import leyline.game.snapshot.GsmSnapshot
import leyline.game.snapshot.ZoneSnapshot
import leyline.game.state.PendingSubmittedTargets
import leyline.game.state.ProjectionState
import leyline.game.state.ProjectionViewerRole
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/** An activation its mode request stages is held until Forge admits or abandons it. */
class StagedActivationHoldTest :
    FunSpec({
        tags(UnitTag)

        beforeSpec { ForgeCatalog.initializeLocalization() }

        for (abilityId in listOf(9, 99_999, 100_000, 100_001, 352_269)) {
            test("a staged activation stays visible to both viewers and retires for Forge ability $abilityId") {
                val source = ForgeCardId(10)
                val snapshot =
                    GsmSnapshot.forTest(
                        objects = mapOf(source to CardSnapshot(source, "Modal Source", 9001, SeatId(1), SeatId(1))),
                        zones = mapOf(ZoneIds.STACK to ZoneSnapshot(ZoneIds.STACK, ZoneType.Stack, null, Visibility.Public, emptyList())),
                    )
                val input = compilerInput(snapshot)
                val environment = compilerEnvironment()
                val player = SeatId(1)
                val observer = SeatId(2)
                val key = StackAbilityKey.FromAbility(abilityId)
                val intent =
                    ViewerProjectionIntent.of(
                        listOf(
                            ProjectionSupplement.PreStackAbility(
                                abilityId,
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

                fun viewer(
                    seat: SeatId,
                    prior: ProjectionState,
                    frame: Int,
                    intent: ViewerProjectionIntent = ViewerProjectionIntent.EMPTY,
                ) = StateProjectionCompiler.ViewerInput(
                    input.copy(
                        previousSnapshot = prior.viewerCursors[seat]?.previousSnapshot,
                        gameStateId = input.gameStateId + frame,
                        viewingSeatId = seat.value,
                    ),
                    intent,
                    role = if (seat == player) ProjectionViewerRole.Player else ProjectionViewerRole.Observer,
                )

                val initial = ProjectionState.initial()
                val stagedState =
                    StateProjectionCompiler
                        .compileViewers(
                            environment,
                            initial,
                            listOf(viewer(player, initial, 0, intent), viewer(observer, initial, 0, intent)),
                        ).transition.nextState
                val stagedId = stagedState.identities.keyToInstanceId.getValue(key)
                assertSoftly {
                    stagedState.viewerCursors.getValue(player).pendingSubmittedTargets shouldBe
                        PendingSubmittedTargets(stagedId, player, version = 1, targetsSubmitted = false)
                    stagedState.viewerCursors.getValue(observer).pendingSubmittedTargets shouldBe null
                }

                // An intervening decision before admission, with the observer rendered first.
                val held =
                    StateProjectionCompiler.compileViewers(
                        environment,
                        stagedState,
                        listOf(viewer(observer, stagedState, 1), viewer(player, stagedState, 1)),
                    )
                val heldState = held.transition.nextState
                heldState.identities.keyToInstanceId[key] shouldBe stagedId
                for (view in held.viewers) {
                    view.result.projectionSnapshot.stack.entries
                        .map { it.forgeAbilityId } shouldBe listOf(abilityId)
                    view.result.gsm.annotationsList
                        .none { AnnotationType.AbilityInstanceDeleted in it.typeList } shouldBe true
                }

                // No admission or target submission. Only the player consumes the hold.
                val consume = ViewerProjectionIntent.of(listOf(ProjectionSupplement.SubmitPendingTargets(stagedId, player, 1)))
                val closed =
                    StateProjectionCompiler.compileViewers(
                        environment,
                        heldState,
                        listOf(viewer(player, heldState, 2, consume), viewer(observer, heldState, 2)),
                    )
                val closedState = closed.transition.nextState
                closedState.viewerCursors.values.all { it.pendingSubmittedTargets == null } shouldBe true
                for (view in closed.viewers) {
                    view.result.projectionSnapshot.stack.entries
                        .shouldBeEmpty()
                    view.result.gsm.annotationsList
                        .none { AnnotationType.PlayerSubmittedTargets in it.typeList } shouldBe true
                }
                closedState.identities.keyToInstanceId[key] shouldBe null
                closedState.identities.instanceIdToKey[stagedId] shouldBe key
                val repeated =
                    StateProjectionCompiler.compileViewers(
                        environment,
                        closedState,
                        listOf(viewer(player, closedState, 3, intent), viewer(observer, closedState, 3, intent)),
                    )
                val allocated =
                    repeated.transition.nextState.identities.keyToInstanceId
                        .getValue(key)
                allocated shouldNotBe stagedId
                for (view in repeated.viewers) {
                    view.result.gsm.annotationsList
                        .filter { AnnotationType.AbilityInstanceCreated in it.typeList }
                        .flatMap { it.affectedIdsList } shouldBe listOf(allocated.value)
                }
            }
        }
    })

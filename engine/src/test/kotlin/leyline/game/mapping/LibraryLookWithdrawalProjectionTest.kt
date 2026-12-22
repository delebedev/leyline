package leyline.game.mapping

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.snapshot.CardSnapshot
import leyline.game.snapshot.GsmSnapshot
import leyline.game.snapshot.SeatSnapshot
import leyline.game.snapshot.ZoneSnapshot
import leyline.game.state.ProjectionState
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

class LibraryLookWithdrawalProjectionTest :
    FunSpec({
        tags(UnitTag)

        test("a seat that loses a library look gets the card hidden while the seat that keeps it does not") {
            val top = ForgeCardId(30)
            val both = libraryLookSnapshot(1, top, setOf(SeatId(1), SeatId(2)))
            val ownerOnly = libraryLookSnapshot(2, top, setOf(SeatId(2)))

            fun viewers(
                snapshot: GsmSnapshot,
                previous: GsmSnapshot?,
            ) = listOf(1, 2).map { StateProjectionCompiler.ViewerInput(compilerInput(snapshot, previous).copy(viewingSeatId = it)) }
            val full = StateProjectionCompiler.compileViewers(compilerEnvironment(), ProjectionState.initial(), viewers(both, null))
            val topId =
                full.transition.nextState.identities.keyToInstanceId
                    .getValue(top)
                    .value
            val diff = StateProjectionCompiler.compileViewers(compilerEnvironment(), full.transition.nextState, viewers(ownerOnly, both))

            fun GameStateMessage.top() = gameObjectsList.filter { it.instanceId == topId }
            assertSoftly {
                full.viewers.map {
                    it.result.gsm
                        .top()
                        .single()
                        .visibility
                } shouldContainExactly
                    listOf(Visibility.Private, Visibility.Private)
                // protocol: IdentityAndZones.look-withdrawn
                diff.viewers[0]
                    .result.gsm
                    .top()
                    .map { it.visibility to it.grpId } shouldContainExactly
                    listOf(Visibility.Hidden to 0)
                diff.viewers[1]
                    .result.gsm
                    .top()
                    .none { it.visibility == Visibility.Hidden } shouldBe true
            }
        }
    })

private fun libraryLookSnapshot(
    gameStateId: Int,
    top: ForgeCardId,
    mayLook: Set<SeatId>,
): GsmSnapshot =
    GsmSnapshot.forTest(
        matchId = "compiler",
        gameStateId = gameStateId,
        seats =
            listOf(
                SeatSnapshot(SeatId(1), 20, 20, 7),
                SeatSnapshot(SeatId(2), 20, 20, 7),
            ),
        objects = mapOf(top to CardSnapshot(top, "Island", 9003, SeatId(2), SeatId(2), mayLookSeatIds = mayLook)),
        zones =
            linkedMapOf(
                ZoneIds.P2_LIBRARY to
                    ZoneSnapshot(ZoneIds.P2_LIBRARY, ZoneType.Library, SeatId(2), Visibility.Hidden, listOf(top)),
            ),
    )

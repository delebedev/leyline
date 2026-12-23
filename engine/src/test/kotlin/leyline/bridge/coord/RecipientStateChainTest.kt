package leyline.bridge.coord

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.types.SeatId
import leyline.game.InMemoryCardRepository
import leyline.game.state.GameBridge
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType

class RecipientStateChainTest :
    FunSpec({
        tags(UnitTag)

        fun state(
            id: Int,
            type: GameStateType = GameStateType.Diff,
        ) = GREToClientMessage
            .newBuilder()
            .setType(GREMessageType.GameStateMessage_695e)
            .setGameStateId(id)
            .setGameStateMessage(GameStateMessage.newBuilder().setType(type).setGameStateId(id))
            .build()

        fun List<GREToClientMessage>.links() = map { it.gameStateMessage.gameStateId to it.gameStateMessage.prevGameStateId }

        // protocol: Messages.prev-last-received
        for (people in 2..4) {
            test("with $people people, a state another person got in private is never named as the previous one") {
                val seats = (1..people).map(::SeatId)
                val coordinator = GameBridge(cardRepository = InMemoryCardRepository()).cutCoordinator
                seats.forEach { coordinator.registerViewer(it) }

                fun send(
                    seat: SeatId,
                    vararg states: GREToClientMessage,
                ) = coordinator.enqueueCommittedBatchForTest(seat, states.toList())

                fun links(seat: SeatId) = coordinator.drain(seat).flatten().links()

                seats.forEach { send(it, state(1, GameStateType.Full)) }
                seats.forEach { send(it, state(1 + it.value)) } // one private state each
                seats.forEach { send(it, state(10)) }
                assertSoftly {
                    seats.forEach { links(it) shouldBe listOf(1 to 0, 1 + it.value to 1, 10 to 1 + it.value) }
                }

                send(seats.last(), state(11, GameStateType.Full)) // rejoin
                seats.forEach { send(it, state(12)) }
                assertSoftly {
                    seats.dropLast(1).forEach { links(it) shouldBe listOf(12 to 10) }
                    links(seats.last()) shouldBe listOf(11 to 0, 12 to 11)
                }
            }
        }

        test("a Full state starts the chain over and other messages pass through") {
            val chain = RecipientStateChain()
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.SelectNreq)
                    .setGameStateId(8)
                    .build()

            chain.link(listOf(state(1, GameStateType.Full), state(2)))
            val rejoined = chain.link(listOf(state(8, GameStateType.Full), prompt, state(9)))

            assertSoftly {
                rejoined.first().gameStateMessage.prevGameStateId shouldBe 0
                rejoined[1] shouldBe prompt
                rejoined.last().gameStateMessage.prevGameStateId shouldBe 8
            }
        }
    })

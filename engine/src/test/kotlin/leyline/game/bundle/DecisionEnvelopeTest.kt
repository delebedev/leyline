package leyline.game.bundle

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import wotc.mtgo.gre.external.messaging.Messages.*

class DecisionEnvelopeTest :
    FunSpec({
        tags(UnitTag)

        fun violations(message: GREToClientMessage): List<String> =
            InvariantChecker().apply { process(message) }.violations.map { it.check }

        test("only the decision state may announce a pending message") {
            fun state(
                update: GameStateUpdate,
                pending: Int,
            ): GREToClientMessage =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.GameStateMessage_695e)
                    .setGameStateMessage(
                        GameStateMessage
                            .newBuilder()
                            .setType(GameStateType.Full)
                            .setGameStateId(1)
                            .setUpdate(update)
                            .setPendingMessageCount(pending),
                    ).build()

            // protocol: Messages.hifi-no-pending
            assertSoftly {
                violations(state(GameStateUpdate.SendHiFi, 0)).shouldBeEmpty()
                violations(state(GameStateUpdate.SendAndRecord, 1)).shouldBeEmpty()
                violations(state(GameStateUpdate.SendHiFi, 1)) shouldBe listOf(InvariantCheck.HiFiPending.id)
            }
        }

        test("inactive offers cannot carry execution details from an active action") {
            val plain =
                Action
                    .newBuilder()
                    .setActionType(ActionType.Cast)
                    .setInstanceId(101)
                    .build()

            fun request(
                active: Action,
                inactive: Action,
            ): GREToClientMessage =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.ActionsAvailableReq_695e)
                    .setGameStateId(3)
                    .setActionsAvailableReq(ActionsAvailableReq.newBuilder().addActions(active).addInactiveActions(inactive))
                    .build()

            // protocol: ActionsAvailableReq.inactive-no-execution
            for (withDetail in listOf(
                plain.toBuilder().addTargets(TargetSelection.getDefaultInstance()).build(),
                plain.toBuilder().setAutoTapSolution(AutoTapSolution.getDefaultInstance()).build(),
                plain.toBuilder().addManaPaymentOptions(ManaPaymentOption.getDefaultInstance()).build(),
                plain.toBuilder().addManaSelections(ManaSelection.getDefaultInstance()).build(),
            )) {
                violations(request(withDetail, plain)).shouldBeEmpty()
                violations(request(plain, withDetail)) shouldBe listOf(InvariantCheck.InactiveExecution.id)
            }
        }
    })

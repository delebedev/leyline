package leyline.match

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import leyline.testkit.assignDamageResp
import wotc.mtgo.gre.external.messaging.Messages.FailureReason
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

private val DOUBLE_BLOCK_AI =
    listOf(
        ScriptedAction.Block(mapOf("Grizzly Bears" to "Craw Wurm", "Runeclaw Bear" to "Craw Wurm")),
        ScriptedAction.PassPriority,
    )

/**
 * A damage division the request does not allow stays open: the host rejects it with
 * `InvalidOptionSelection` and sends the same request again under a fresh msgId.
 */
class DamageAssignmentRetryTest :
    SessionTest({
        session(
            "a division that does not add up to the attacker's damage is refused and asked again",
            puzzleFile = "data/puzzles/double-block-damage-assign.pzl",
            aiScript = DOUBLE_BLOCK_AI,
        ) {
            val wurm = humanBattlefieldCreatures().single().first
            passUntil(maxPasses = 5) { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
            declareAttackers(listOf(wurm))
            passUntil(maxPasses = 4) { allMessages.any { it.hasAssignDamageReq() } } shouldBe true
            val offered = allMessages.last { it.hasAssignDamageReq() }
            val assigner = offered.assignDamageReq.damageAssignersList.single()
            // protocol: AssignDamageReq.proposal-total
            assigner.assignmentsList.map { it.assignedDamage } shouldBe listOf(2, 4)

            val lethalOnly = assigner.assignmentsList.map { it.instanceId to it.minDamage }
            val beforeRejection = messageSnapshot()
            assignDamage(listOf(assigner.instanceId to lethalOnly))
            val afterRejection = messagesSince(beforeRejection)
            val rejection = afterRejection.single { it.type == GREMessageType.IllegalRequest }
            val retry = afterRejection.single { it.hasAssignDamageReq() }
            assertSoftly {
                rejection.illegalRequestMessage.reason shouldBe FailureReason.InvalidOptionSelection
                rejection.illegalRequestMessage.invalidMessage.respId shouldBe offered.msgId
                retry.msgId shouldBeGreaterThan rejection.msgId
                retry.gameStateId shouldBe offered.gameStateId
                retry.assignDamageReq shouldBe offered.assignDamageReq
                afterRejection.none { it.type == GREMessageType.AssignDamageConfirmation_695e } shouldBe true
            }

            val split = listOf(assigner.instanceId to assigner.assignmentsList.map { it.instanceId to 3 })
            val beforeStale = messageSnapshot()
            send(
                assignDamageResp(split)
                    .toBuilder()
                    .setSystemSeatId(1)
                    .setRespId(offered.msgId)
                    .setGameStateId(offered.gameStateId)
                    .build(),
            )
            drainSink()
            val afterStale = messagesSince(beforeStale)
            assertSoftly {
                afterStale.single { it.type == GREMessageType.IllegalRequest }.illegalRequestMessage.reason shouldBe
                    FailureReason.ReqRespMismatch
                afterStale.none(GREToClientMessage::hasAssignDamageReq) shouldBe true
                latestPromptMsgId() shouldBe retry.msgId
            }

            val accepted = messageSnapshot()
            assignDamage(split)
            messagesSince(accepted).firstOrNull { it.type == GREMessageType.AssignDamageConfirmation_695e }.shouldNotBeNull()
            passUntil(maxPasses = 6) { ai.getCreaturesInPlay().isEmpty() } shouldBe true
        }
    })

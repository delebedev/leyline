package leyline.tooling.headless

import forge.game.zone.ZoneType
import leyline.bridge.handoff.PendingActionKind
import leyline.bridge.types.SeatId
import leyline.game.state.GameBridge
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.DamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

internal class MatchFlowCombatDriver(
    private val seatId: SeatId,
    private val bridge: () -> GameBridge,
    private val submitOperation: (ClientToGREMessage, String, () -> Boolean) -> Boolean,
    private val submitAndAwaitPromptOperation: (ClientToGREMessage, String, (GREToClientMessage) -> Boolean, () -> Boolean) -> Boolean,
    private val messageSnapshot: () -> Int,
    private val messagesSince: (Int) -> List<GREToClientMessage>,
    private val submitWithGsId: (ClientToGREMessage) -> ClientToGREMessage,
) {
    /** Human's creatures on the battlefield: (instanceId, cardName). */
    fun humanBattlefieldCreatures(): List<Pair<Int, String>> {
        val bridge = bridge()
        val player = bridge.getPlayer(seatId) ?: return emptyList()
        return player
            .getZone(ZoneType.Battlefield)
            .cards
            .filter { it.isCreature }
            .map { bridge.instanceId(it) to it.name }
    }

    fun declareAttackers(
        attackerInstanceIds: List<Int>,
        completeWhen: () -> Boolean = { false },
    ) {
        declareAttackers(attackerInstanceIds, defaultDamageRecipients(attackerInstanceIds), completeWhen)
    }

    fun declareAttackers(
        attackerInstanceIds: List<Int>,
        damageRecipients: Map<Int, DamageRecipient>,
        completeWhen: () -> Boolean = { false },
    ) = declareAttackers(
        declareAttackersResp(attackers = attackerInstanceIds, damageRecipients = damageRecipients),
        submitAttackersReq(seatId.value),
        completeWhen,
    )

    /** Sends an attacker [selection], waits for its echoed request, then sends [done]. */
    fun declareAttackers(
        selection: ClientToGREMessage,
        done: ClientToGREMessage,
        completeWhen: () -> Boolean = { false },
    ) {
        if (
            submitAndAwaitPrompt(
                submitWithGsId(selection),
                "attacker selection",
                GREToClientMessage::hasDeclareAttackersReq,
                completeWhen,
            )
        ) {
            return
        }

        submit(submitWithGsId(done), "attacker declaration", completeWhen)
    }

    fun declareNoAttackers(completeWhen: () -> Boolean = { false }) {
        declareAttackers(emptyList(), completeWhen)
    }

    fun toggleAttackers(
        attackerInstanceIds: List<Int>,
        attackerAlternatives: Map<Int, Int> = emptyMap(),
        damageRecipients: Map<Int, DamageRecipient> = defaultDamageRecipients(attackerInstanceIds),
    ): List<GREToClientMessage> {
        val recipients = damageRecipients.ifEmpty { defaultDamageRecipients(attackerInstanceIds) }
        val snap = messageSnapshot()
        submitAndAwaitPrompt(
            submitWithGsId(
                declareAttackersResp(
                    attackers = attackerInstanceIds,
                    attackerAlternatives = attackerAlternatives,
                    damageRecipients = recipients,
                ),
            ),
            "attacker selection",
            GREToClientMessage::hasDeclareAttackersReq,
        )
        return messagesSince(snap)
    }

    fun deselectAttackers(attackerInstanceIds: List<Int>): List<GREToClientMessage> {
        val snap = messageSnapshot()
        submitAndAwaitPrompt(
            submitWithGsId(declareAttackersResp(attackers = attackerInstanceIds)),
            "attacker selection",
            GREToClientMessage::hasDeclareAttackersReq,
        )
        return messagesSince(snap)
    }

    fun submitAttackers() {
        checkDeclaring(PendingActionKind.DECLARE_ATTACKERS)
        submit(submitWithGsId(submitAttackersReq(seatId.value)), "attacker declaration")
    }

    fun declareAllAttackers() {
        submit(
            submitWithGsId(declareAttackersResp(autoDeclare = true, autoDeclareTarget = defaultOpponentSeat())),
            "attacker selection",
        )
    }

    fun declareBlockers(
        assignments: Map<Int, Int>,
        completeWhen: () -> Boolean = { false },
    ) = declareBlockers(declareBlockersResp(assignments), submitBlockersReq(seatId.value), completeWhen)

    /** Sends a blocker [selection], waits for its echoed request, then sends [done]. */
    fun declareBlockers(
        selection: ClientToGREMessage,
        done: ClientToGREMessage,
        completeWhen: () -> Boolean = { false },
    ) {
        if (
            submitAndAwaitPrompt(
                submitWithGsId(selection),
                "blocker selection",
                GREToClientMessage::hasDeclareBlockersReq,
                completeWhen,
            )
        ) {
            return
        }

        submit(submitWithGsId(done), "blocker declaration", completeWhen)
    }

    fun declareNoBlockers(
        done: ClientToGREMessage = submitBlockersReq(seatId.value),
        completeWhen: () -> Boolean = { false },
    ) {
        submit(submitWithGsId(done), "blocker declaration", completeWhen)
    }

    fun toggleBlockers(assignments: Map<Int, Int>): List<GREToClientMessage> {
        val snap = messageSnapshot()
        submitAndAwaitPrompt(
            submitWithGsId(declareBlockersResp(assignments)),
            "blocker selection",
            GREToClientMessage::hasDeclareBlockersReq,
        )
        return messagesSince(snap)
    }

    fun deselectBlocker(blockerInstanceId: Int): List<GREToClientMessage> {
        val snap = messageSnapshot()
        submitAndAwaitPrompt(
            submitWithGsId(declareBlockersRespDeselect(blockerInstanceId)),
            "blocker selection",
            GREToClientMessage::hasDeclareBlockersReq,
        )
        return messagesSince(snap)
    }

    fun submitBlockers() {
        checkDeclaring(PendingActionKind.DECLARE_BLOCKERS)
        submit(submitWithGsId(submitBlockersReq(seatId.value)), "blocker declaration")
    }

    fun assignDamage(assigners: List<Pair<Int, List<Pair<Int, Int>>>>) {
        submit(submitWithGsId(assignDamageResp(assigners)), "damage assignment")
    }

    /**
     * A second submit would be stamped for the next priority window, which the
     * session accepts and then waits on until the bridge times out.
     */
    private fun checkDeclaring(kind: PendingActionKind) {
        val pending = bridge().actionBridge(seatId).getPending()
        check(pending?.state?.kind == kind) {
            "No $kind window to submit (pending: ${pending?.state?.kind}); declareAttackers and declareBlockers already submit"
        }
    }

    private fun submit(
        message: ClientToGREMessage,
        description: String,
        completeWhen: () -> Boolean = { false },
    ): Boolean = submitOperation(message, description, completeWhen)

    private fun submitAndAwaitPrompt(
        message: ClientToGREMessage,
        description: String,
        predicate: (GREToClientMessage) -> Boolean,
        completeWhen: () -> Boolean = { false },
    ): Boolean = submitAndAwaitPromptOperation(message, description, predicate, completeWhen)

    /** Whom an attack goes at when the caller names nobody: the next player still in the game. */
    fun defaultOpponentSeat(): Int {
        val bridge = bridge()
        val attacker = checkNotNull(bridge.getPlayer(seatId))
        return checkNotNull(attacker.opponents.firstOrNull()?.let(bridge::seatOf)).value
    }

    private fun defaultDamageRecipients(attackerInstanceIds: List<Int>): Map<Int, DamageRecipient> =
        attackerInstanceIds.associateWith {
            DamageRecipient
                .newBuilder()
                .setType(wotc.mtgo.gre.external.messaging.Messages.DamageRecType.Player_a0e5)
                .setPlayerSystemSeatId(defaultOpponentSeat())
                .build()
        }
}

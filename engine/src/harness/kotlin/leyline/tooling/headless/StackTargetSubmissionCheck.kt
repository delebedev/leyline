package leyline.tooling.headless

import leyline.game.codes.DetailKeys
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate
import wotc.mtgo.gre.external.messaging.Messages.SelectAction
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/**
 * Compares an echoed single stack target with its persistent row, using only what each seat saw.
 * A cost window can publish the row before the submission marker, so retain live rows across Diffs.
 * Interactive choices without an echoed selection, and choices outside the stack, are not judged.
 */
class StackTargetSubmissionCheck {
    private data class Choice(
        val source: Int,
        val index: Int,
        val prompt: Int,
        val target: Int,
    ) {
        fun matches(row: AnnotationInfo): Boolean =
            row.affectedIdsList == listOf(target) &&
                row.detail(DetailKeys.INDEX) == index &&
                row.detail(DetailKeys.PROMPT_ID) == prompt
    }

    private class Seat {
        var stack = emptySet<Int>()
        var choice: Choice? = null
        val rows = mutableMapOf<Int, AnnotationInfo>()
    }

    private val seats = mutableMapOf<Int, Seat>()

    var submissionsChecked = 0
        private set

    fun seed(
        gsm: GameStateMessage,
        seatIds: List<Int>,
    ) {
        seatIds.forEach { seat ->
            seats[seat] = Seat().also { absorb(gsm, it) }
        }
    }

    fun process(
        msg: GREToClientMessage,
        report: (Int, String) -> Unit,
    ) {
        for (seat in msg.systemSeatIdsList) {
            val state = seats.getOrPut(seat, ::Seat)
            if (msg.hasSelectTargetsReq()) {
                val request = msg.selectTargetsReq
                val group = request.targetsList.singleOrNull()
                val target = group?.targetsList?.singleOrNull { it.legalAction == SelectAction.Unselect }?.targetInstanceId
                state.choice =
                    if (group != null && target != null && target in state.stack && request.sourceId in state.stack) {
                        Choice(request.sourceId, group.targetIdx, group.prompt.promptId, target)
                    } else {
                        null
                    }
            }
            if (msg.hasGameStateMessage()) {
                checkState(msg.gameStateMessage, state, seat, report)
            }
        }
    }

    private fun checkState(
        gsm: GameStateMessage,
        state: Seat,
        seat: Int,
        report: (Int, String) -> Unit,
    ) {
        val updated = absorb(gsm, state)
        val choice = state.choice ?: return
        if (choice.source !in state.stack) {
            state.choice = null
            return
        }
        // A row for this very choice emitted during payment must not be attached to a permanent.
        updated.filter { it.affectorId !in state.stack && choice.matches(it) }.forEach { row ->
            report(gsm.gameStateId, "seat $seat: TargetSpec ${row.id} for $choice names non-stack owner ${row.affectorId}")
        }
        val submitted =
            gsm.annotationsList.any {
                AnnotationType.PlayerSubmittedTargets in it.typeList && it.affectorId == seat && choice.source in it.affectedIdsList
            }
        if (!submitted) return
        state.choice = null
        submissionsChecked++
        val rows = state.rows.values.filter { it.affectorId == choice.source && it.detail(DetailKeys.INDEX) == choice.index }
        if (rows.singleOrNull()?.let(choice::matches) != true) {
            report(gsm.gameStateId, "seat $seat: expected one TargetSpec for $choice; rows=${rows.map { it.id to it.affectedIdsList }}")
        }
    }

    private fun absorb(
        gsm: GameStateMessage,
        state: Seat,
    ): List<AnnotationInfo> {
        if (gsm.type == GameStateType.Full || gsm.update == GameStateUpdate.Undo) {
            state.choice = null
            state.stack = emptySet()
            state.rows.clear()
        }
        gsm.zonesList.firstOrNull { it.type == ZoneType.Stack }?.let { state.stack = it.objectInstanceIdsList.toSet() }
        gsm.diffDeletedPersistentAnnotationIdsList.forEach(state.rows::remove)
        return gsm.persistentAnnotationsList.filter { AnnotationType.TargetSpec in it.typeList }.also { rows ->
            rows.forEach { state.rows[it.id] = it }
        }
    }

    private companion object {
        fun AnnotationInfo.detail(key: String): Int? = detailsList.firstOrNull { it.key == key }?.valueInt32List?.singleOrNull()
    }
}

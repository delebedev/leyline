package leyline.game.bundle

import kotlinx.serialization.Serializable
import leyline.game.annotations.AnnotationOrderEnforcer
import leyline.game.annotations.PhaseOrStepFirstRule
import leyline.game.annotations.TransferCategory
import leyline.game.codes.DetailKeys
import leyline.game.data.CardRepository
import leyline.game.mapping.ZoneIds
import wotc.mtgo.gre.external.messaging.Messages.*
import kotlin.collections.iterator
import kotlin.text.get

/**
 * Runtime checker for GRE message streams. Shared by test assertions and
 * post-hoc diagnostics.
 *
 * The default selection is [InvariantSelection.protocolFacts], every check.
 * [cardRepository] proves linked-face identity when a search discloses the parent.
 */
class InvariantChecker(
    private val selection: InvariantSelection = InvariantSelection.protocolFacts(),
    cardRepository: CardRepository? = null,
) {
    @Serializable
    data class Violation(
        val seq: Int,
        val gsId: Int,
        val check: String,
        val message: String,
    )

    // --- Tracked state ---

    private val accumulator = RuntimeAccumulator()
    private val seenGsIds = mutableSetOf<Int>()
    private var lastReceivedGsId = 0
    private var highWaterGsId = 0
    private val seenMsgIds = mutableMapOf<Pair<Int, Int>, GREMessageType>()
    private var messageIndex = 0
    private val aicAffectorByAbilityIid = mutableMapOf<Int, Int>()
    private val viewerIdentity = ViewerIdentityCheck(cardRepository)
    private val seatState = SeatStateCheck()
    private val detailKeys = lazy { AnnotationDetailKeyCheck() }

    /** Known-gap lines for annotation detail keys the stream emitted; see [KnownAnnotationDetailKeys]. */
    val knownAnnotationDetailKeys: Set<String> get() = if (detailKeys.isInitialized()) detailKeys.value.knownSeen else emptySet()

    private val _violations = mutableListOf<Violation>()
    val violations: List<Violation> get() = _violations

    private val needsRuntimeAccumulator =
        selection.includes(InvariantCheck.PhaseFirst) ||
            selection.includes(InvariantCheck.AnnotationOrdering) ||
            selection.includes(InvariantCheck.ZoneTransitionIdentity)

    // --- Public API ---

    /** Process a single GRE message through the selected checks. */
    fun process(msg: GREToClientMessage) {
        messageIndex++

        if (selection.includes(InvariantCheck.InactiveExecution) && msg.hasActionsAvailableReq()) {
            checkInactiveActions(msg)
        }
        if (selection.includes(InvariantCheck.MsgIdUnique)) {
            checkMsgIdUnique(msg)
        }
        if (selection.includes(InvariantCheck.ViewerIdentity)) {
            viewerIdentity.check(msg) { atGsId, message -> record(atGsId, InvariantCheck.ViewerIdentity.id, message) }
        }
        if (SEAT_STATE_CHECKS.any(selection::includes)) {
            seatState.check(msg) { check, atGsId, message -> record(atGsId, check.id, message) }
        }

        if (msg.hasGameStateMessage()) {
            val gsm = msg.gameStateMessage
            checkGsIdChain(gsm)
            if (selection.includes(InvariantCheck.HiFiPending) && gsm.update == GameStateUpdate.SendHiFi && gsm.pendingMessageCount != 0) {
                record(gsm.gameStateId, InvariantCheck.HiFiPending.id, "SendHiFi carries pendingMessageCount=${gsm.pendingMessageCount}")
            }
            if (selection.includes(InvariantCheck.PersistentPacket)) {
                checkPersistentPacket(gsm)
            }
            if (selection.includes(InvariantCheck.AnnotationDetailKeys)) {
                detailKeys.value.check(gsm) { record(gsm.gameStateId, InvariantCheck.AnnotationDetailKeys.id, it) }
            }
            if (selection.includes(InvariantCheck.AnnotationOrdering)) {
                checkAnnotationOrdering(gsm)
            }
            if (selection.includes(InvariantCheck.PhaseFirst)) {
                checkPhaseFirst(gsm)
            }
            if (selection.includes(InvariantCheck.PhaseStepOnce)) {
                checkPhaseStepOnce(gsm)
            }
            if (selection.includes(InvariantCheck.NextStep)) {
                checkNextStep(gsm)
            }
            if (selection.includes(InvariantCheck.TriggeringObjectZone)) {
                checkTriggeringObjectZone(gsm)
            }
            if (selection.includes(InvariantCheck.ResolutionTransferOrdering)) {
                checkResolutionTransferOrdering(gsm)
            }
            if (selection.includes(InvariantCheck.ModifiedLifeAffector)) {
                checkLifeSources(gsm)
            }
            if (selection.includes(InvariantCheck.AidAffector)) {
                val aidIids = checkAidAffectorConsistency(gsm)
                recordAicAffectorHistory(gsm, aidIids)
            }
        }

        if (needsRuntimeAccumulator) {
            accumulator.process(msg)
        }

        if (msg.hasGameStateMessage() && selection.includes(InvariantCheck.ZoneTransitionIdentity)) {
            checkZoneTransitionIdentity(msg.gameStateMessage)
        }
    }

    /** Process one delivered batch of GRE messages. */
    fun processAll(messages: List<GREToClientMessage>) {
        messages.forEach { process(it) }
        endBatch()
    }

    /** Close one delivered batch: checks that need the whole batch report here. */
    fun endBatch() {
        if (selection.includes(InvariantCheck.ViewerIdentity)) {
            viewerIdentity.endBatch { gsId, message -> record(gsId, InvariantCheck.ViewerIdentity.id, message) }
        }
    }

    /**
     * Check one delivered batch for library cards [seat] may not know; [knowledgeFor] gives what
     * it may know per message from the snapshot, reveals and choice offers behind its cut.
     */
    fun checkLibraryKnowledge(
        messages: List<GREToClientMessage>,
        seat: Int,
        knowledgeFor: (GREToClientMessage) -> LibraryKnowledge?,
    ) {
        if (selection.includes(InvariantCheck.LibraryKnowledge)) {
            viewerIdentity.checkLibraryKnowledge(messages, seat, knowledgeFor) { gsId, message ->
                record(gsId, InvariantCheck.LibraryKnowledge.id, message)
            }
        }
    }

    /** Seed with a Full GSM baseline (e.g. handshake) delivered to [seatIds]. */
    fun seedFull(
        gsm: GameStateMessage,
        seatIds: List<Int> = emptyList(),
    ) {
        accumulator.seedFull(gsm)
        viewerIdentity.seed(gsm, seatIds)
        seatState.seed(gsm, seatIds)
        val gsId = gsm.gameStateId
        seenGsIds.add(gsId)
        lastReceivedGsId = gsId
        if (gsId > highWaterGsId) highWaterGsId = gsId
    }

    /** True if no violations recorded. */
    val isClean: Boolean get() = _violations.isEmpty()

    // --- GsId chain validation (static, no accumulator needed) ---

    companion object {
        private val SEAT_STATE_CHECKS =
            listOf(InvariantCheck.ObjectIdChangedOrigin, InvariantCheck.SubmittedTargetsObject, InvariantCheck.TappedStateAgrees)

        /**
         * Validate hard gsId facts across a message sequence.
         * Returns violations list (empty = all hard gsId facts hold).
         */
        fun validateGsIdChain(
            messages: List<GREToClientMessage>,
            priorGsIds: Set<Int> = emptySet(),
        ): List<Violation> {
            val violations = mutableListOf<Violation>()
            val gsms = messages.filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
            val seen = priorGsIds.toMutableSet()
            var highWater = priorGsIds.maxOrNull() ?: 0

            for ((i, gsm) in gsms.withIndex()) {
                val gsId = gsm.gameStateId
                if (gsId == 0) {
                    violations.add(Violation(i, gsId, "gsid_monotonicity", "gsId not monotonic: got 0, expected > $highWater"))
                    continue
                }
                if (highWater > 0 && gsId <= highWater) {
                    violations.add(
                        Violation(
                            i,
                            gsId,
                            "gsid_monotonicity",
                            "gsId not monotonic: got $gsId, expected > $highWater",
                        ),
                    )
                }
                if (gsId in seen) {
                    violations.add(
                        Violation(i, gsId, "gsid_unique", "Duplicate gsId: $gsId"),
                    )
                }
                if (gsm.prevGameStateId != 0 && gsm.prevGameStateId == gsId) {
                    violations.add(
                        Violation(
                            i,
                            gsId,
                            "gsid_self_ref",
                            "Self-referential prevGsId: gsId=$gsId",
                        ),
                    )
                }
                highWater = maxOf(highWater, gsId)
                seen.add(gsId)
            }
            return violations
        }
    }

    // --- Individual checks ---

    /**
     * A message without a `msgId` names nothing on the stream, so only present values must be unique.
     * Uniqueness is per seat: one message sent to both seats carries one id to each. A message naming
     * no seat counts as one shared stream.
     */
    private fun checkMsgIdUnique(msg: GREToClientMessage) {
        val msgId = msg.msgId
        if (msgId == 0) return
        for (seat in msg.systemSeatIdsList.ifEmpty { listOf(0) }) {
            val earlier = seenMsgIds.putIfAbsent(seat to msgId, msg.type) ?: continue
            record(msg.gameStateId, InvariantCheck.MsgIdUnique.id, "Duplicate msgId $msgId: ${msg.type} repeats $earlier (seat $seat)")
        }
    }

    private fun checkInactiveActions(msg: GREToClientMessage) {
        for (action in msg.actionsAvailableReq.inactiveActionsList) {
            if (action.targetsCount != 0 ||
                action.hasAutoTapSolution() ||
                action.manaPaymentOptionsCount != 0 ||
                action.manaSelectionsCount != 0
            ) {
                record(
                    msg.gameStateId,
                    InvariantCheck.InactiveExecution.id,
                    "Inactive ${action.actionType} for ${action.instanceId} carries targets or payment instructions",
                )
            }
        }
    }

    private fun checkGsIdChain(gsm: GameStateMessage) {
        val gsId = gsm.gameStateId
        if (gsId == 0) {
            if (selection.includes(InvariantCheck.GsIdMonotonicity)) {
                record(gsId, "gsid_monotonicity", "gsId not monotonic: got 0, expected > $highWaterGsId")
            }
            return
        }
        if (
            selection.includes(InvariantCheck.GsIdMonotonicity) &&
            highWaterGsId > 0 &&
            gsId <= highWaterGsId
        ) {
            record(gsId, "gsid_monotonicity", "gsId not monotonic: got $gsId, expected > $highWaterGsId")
        }
        val prev = gsm.prevGameStateId
        if (selection.includes(InvariantCheck.GsIdUnique) && gsId in seenGsIds) {
            record(gsId, "gsid_unique", "Duplicate gsId: $gsId")
        }
        if (selection.includes(InvariantCheck.GsIdNoSelfRef) && prev == gsId) {
            record(gsm.gameStateId, "gsid_self_ref", "Self-referential gsId: gameStateId=${gsm.gameStateId} == prevGameStateId")
        }
        checkPrevStateReceived(gsm)
        highWaterGsId = maxOf(highWaterGsId, gsId)
        seenGsIds.add(gsId)
    }

    /** A regular state continues from the last one received; a `Full` starts over. Undo rewinds, so it may name an older one. */
    private fun checkPrevStateReceived(gsm: GameStateMessage) {
        val prev = gsm.prevGameStateId
        val expected = if (gsm.type == GameStateType.Full) 0 else lastReceivedGsId
        if (
            selection.includes(InvariantCheck.PrevStateReceived) &&
            gsm.update != GameStateUpdate.Undo &&
            prev != expected &&
            prev != gsm.gameStateId
        ) {
            record(
                gsm.gameStateId,
                InvariantCheck.PrevStateReceived.id,
                "prevGameStateId=$prev, but this recipient's previous state is $expected",
            )
        }
        lastReceivedGsId = gsm.gameStateId
    }

    /** Packet-local identity conflicts only; cross-message updates and baselines remain legal. */
    private fun checkPersistentPacket(gsm: GameStateMessage) {
        val emitted = mutableSetOf<Int>()
        val deleted = mutableSetOf<Int>()
        for (row in gsm.persistentAnnotationsList) {
            if (!emitted.add(row.id)) {
                record(gsm.gameStateId, "persistent_packet", "Duplicate persistent annotation id=${row.id}")
            }
        }
        for (id in gsm.diffDeletedPersistentAnnotationIdsList) {
            if (!deleted.add(id)) {
                record(gsm.gameStateId, "persistent_packet", "Duplicate persistent deletion id=$id")
            }
            if (id in emitted) {
                record(gsm.gameStateId, "persistent_packet", "Persistent annotation id=$id is emitted and deleted in one GSM")
            }
        }
    }

    private fun frameEntryStep(gsm: GameStateMessage): Step? =
        if (gsm.type == GameStateType.Diff && gsm.update != GameStateUpdate.Undo) accumulator.turnInfo?.step else null

    /**
     * Rejects a frame [AnnotationOrderEnforcer] would reorder, or whose rules form a
     * cycle the enforcer could only leave in its original order.
     *
     * This enforces the enforcer's order, not the Contract's. Where the two
     * differ ([leyline.game.annotations.ObjectIdChangedFirstRule] for the rows the Contract exempts from
     * identity-first, and [leyline.game.annotations.SameCardIncrementalRule]), the check is stricter
     * than `docs/protocol/stream/annotation-ordering.md`.
     */
    private fun checkAnnotationOrdering(gsm: GameStateMessage) {
        val annotations = gsm.annotationsList
        if (annotations.isEmpty()) return

        AnnotationOrderEnforcer
            .cycle(
                annotations,
                frameEntryStep(gsm),
                persistentAnnotations = gsm.persistentAnnotationsList,
            )?.let { cycle ->
                record(gsm.gameStateId, "annotation_ordering", "${cycle.describe()} (gsId=${gsm.gameStateId})")
                return
            }
        val enforced =
            AnnotationOrderEnforcer.enforce(
                annotations,
                frameEntryStep(gsm),
                persistentAnnotations = gsm.persistentAnnotationsList,
            )
        if (enforced !== annotations) {
            // Find which annotations moved
            for (i in annotations.indices) {
                if (i < enforced.size && annotations[i] !== enforced[i]) {
                    record(
                        gsm.gameStateId,
                        "annotation_ordering",
                        "annotation ordering violation at index $i: " +
                            "had ${annotations[i].typeList} but enforcer moved ${enforced[i].typeList} here " +
                            "(gsId=${gsm.gameStateId})",
                    )
                }
            }
        }
    }

    /** A frame's leading phase markers precede its other rows, as [PhaseOrStepFirstRule] places them. */
    private fun checkPhaseFirst(gsm: GameStateMessage) {
        val annotations = gsm.annotationsList
        val firstPosIdx = annotations.indexOfFirst { AnnotationType.PhaseOrStepModified in it.typeList }
        if (firstPosIdx <= 0) return
        if (PhaseOrStepFirstRule.edges(annotations, frameEntryStep(gsm)).none { (from, to) -> from > to }) return
        record(
            gsm.gameStateId,
            "phase_first",
            "PhaseOrStepModified at index $firstPosIdx, expected 0 (gsId=${gsm.gameStateId})",
        )
    }

    /**
     * A GSM never carries two identical step rows. Whether a row in a later GSM restates a step or
     * announces it entered again (an additional step) is not visible in the stream, so tests that
     * own a transition assert that half of the statement directly.
     */
    private fun checkPhaseStepOnce(gsm: GameStateMessage) {
        val seen = mutableSetOf<List<Any>>()
        for (row in gsm.annotationsList) {
            if (AnnotationType.PhaseOrStepModified !in row.typeList) continue
            val key = listOf(row.detailsList.map { it.key to it.valueInt32List }.sortedBy { it.first }, row.affectedIdsList)
            if (!seen.add(key)) {
                record(
                    gsm.gameStateId,
                    InvariantCheck.PhaseStepOnce.id,
                    "PhaseOrStepModified ${row.detailsList.map { "${it.key}=${it.valueInt32List}" }} repeats a row " +
                        "of the same GSM (gsId=${gsm.gameStateId}, annotation ${row.id})",
                )
            }
        }
    }

    /** Turn information that names a phase says what comes next, except in cleanup. */
    private fun checkNextStep(gsm: GameStateMessage) {
        val turn = gsm.turnInfo
        if (turn.phase == Phase.None_a549 || turn.step == Step.Cleanup_a2cb) return
        val nextIsMain = turn.nextPhase == Phase.Main1_a549 || turn.nextPhase == Phase.Main2_a549
        if (turn.nextPhase == Phase.None_a549 || (turn.nextStep == Step.None_a2cb) != nextIsMain) {
            record(
                gsm.gameStateId,
                InvariantCheck.NextStep.id,
                "turnInfo at ${turn.phase}/${turn.step} names ${turn.nextPhase}/${turn.nextStep} as next (gsId=${gsm.gameStateId})",
            )
        }
    }

    // protocol: ModifiedLife.affector
    private fun checkLifeSources(gsm: GameStateMessage) {
        for (row in gsm.annotationsList) {
            if (AnnotationType.ModifiedLife in row.typeList && row.affectorId == 0) {
                record(
                    gsm.gameStateId,
                    InvariantCheck.ModifiedLifeAffector.id,
                    "ModifiedLife id=${row.id} affected=${row.affectedIdsList} has no source",
                )
            }
        }
    }

    /** A `TriggeringObject` row's `source_zone` names a zone of the layout. */
    private fun checkTriggeringObjectZone(gsm: GameStateMessage) {
        for (row in gsm.persistentAnnotationsList) {
            if (AnnotationType.TriggeringObject !in row.typeList) continue
            val zone =
                row.detailsList
                    .firstOrNull { it.key == DetailKeys.SOURCE_ZONE }
                    ?.valueInt32List
                    ?.singleOrNull() ?: continue
            if (zone !in ZoneIds.REVEALED_P1..ZoneIds.sideboardOf(4)) {
                record(
                    gsm.gameStateId,
                    InvariantCheck.TriggeringObjectZone.id,
                    "TriggeringObject id=${row.id} affector=${row.affectorId} affected=${row.affectedIdsList} " +
                        "carries source_zone $zone, which names no zone",
                )
            }
        }
    }

    /**
     * Resolve-category transfers sit where their resolution bracket puts them.
     *
     * Each [AnnotationType.ResolutionStart] pairs with the
     * [AnnotationType.ResolutionComplete] that names the same `affectorId`,
     * the resolving object. A stack-exit transfer belongs to the bracket whose
     * object it moves, by that id or by the `orig_id` of the same-GSM
     * [AnnotationType.ObjectIdChanged] that renamed it, and must follow that
     * bracket's ResolutionComplete. When it names no bracket's object and the
     * GSM holds one bracket, it belongs to that one; with several, it is
     * skipped. A non-stack transfer is an effect of a resolving object and
     * must lie inside some bracket.
     */
    private fun checkResolutionTransferOrdering(gsm: GameStateMessage) {
        val annotations = gsm.annotationsList
        val brackets =
            annotations
                .withIndex()
                .filter { AnnotationType.ResolutionStart in it.value.typeList }
                .mapNotNull { (rsIdx, rs) ->
                    val rcIdx =
                        (rsIdx + 1 until annotations.size).firstOrNull { k ->
                            AnnotationType.ResolutionComplete in annotations[k].typeList &&
                                annotations[k].affectorId == rs.affectorId
                        } ?: return@mapNotNull null
                    ResolutionBracket(rs.affectorId, rsIdx, rcIdx)
                }
        if (brackets.isEmpty()) return
        val gsId = gsm.gameStateId
        annotations.forEachIndexed { idx, ann ->
            if (AnnotationType.ZoneTransfer_af5a !in ann.typeList) return@forEachIndexed
            val isResolve =
                ann.detailsList.any { detail ->
                    detail.key == DetailKeys.CATEGORY &&
                        detail.valueStringList.firstOrNull() == TransferCategory.Resolve.label
                }
            if (!isResolve) return@forEachIndexed
            val srcZone = ann.detailInt(DetailKeys.ZONE_SRC)
            val affected = ann.affectedIdsList.firstOrNull() ?: 0
            val expected =
                if (srcZone == ZoneIds.STACK) {
                    val bracket = stackExitBracket(annotations, affected, brackets) ?: return@forEachIndexed
                    if (idx > bracket.rcIdx) return@forEachIndexed
                    "after RC=${bracket.rcIdx}"
                } else {
                    if (brackets.any { idx > it.rsIdx && idx < it.rcIdx }) return@forEachIndexed
                    "inside a RS..RC bracket"
                }
            record(
                gsId,
                "resolution_transfer_ordering",
                "Resolve-category ZoneTransfer affected=$affected at index $idx " +
                    "not $expected (srcZone=$srcZone, gsId=$gsId)",
            )
        }
    }

    private data class ResolutionBracket(
        val sourceId: Int,
        val rsIdx: Int,
        val rcIdx: Int,
    )

    private fun stackExitBracket(
        annotations: List<AnnotationInfo>,
        movedId: Int,
        brackets: List<ResolutionBracket>,
    ): ResolutionBracket? {
        val origIds =
            annotations
                .filter { AnnotationType.ObjectIdChanged in it.typeList && it.detailInt(DetailKeys.NEW_ID) == movedId }
                .flatMap { it.affectedIdsList + it.detailInt(DetailKeys.ORIG_ID) }
                .toSet() + movedId
        return brackets.firstOrNull { it.sourceId in origIds } ?: brackets.singleOrNull()
    }

    /**
     * Verify that an [AnnotationType.AbilityInstanceDeleted]'s `affectorId`
     * matches the `affectorId` of the earlier [AnnotationType.AbilityInstanceCreated]
     * for the same ability instance id (the AID/AIC's `affectedIds[0]`).
     *
     * Catches identity drift such as the saga T5 chapter-III + transform
     * regression, where AID emits with the post-transform source iid even
     * though AIC was emitted with the pre-transform source iid.
     *
     * Detection only — the matching producer-side fix lands when ability
     * lineage tracking lands.
     *
     * Wired in [process] BEFORE [recordAicAffectorHistory] so an AID in
     * GSM N is only checked against AICs from GSM 1..N-1; same-GSM AIC+AID
     * pairs (mana brackets) do not interact through this map.
     *
     * The AIC entry is pruned after the AID check fires so it does not leak
     * across re-emissions.
     *
     * Returns the set of ability iids that were AID'd in this GSM, so
     * [recordAicAffectorHistory] can skip storing AICs whose ability was
     * already closed in the same GSM (otherwise same-GSM AIC+AID pairs
     * would leak the AIC entry into the map indefinitely).
     */
    private fun checkAidAffectorConsistency(gsm: GameStateMessage): Set<Int> {
        val aidIids = mutableSetOf<Int>()
        for (ann in gsm.annotationsList) {
            if (AnnotationType.AbilityInstanceDeleted !in ann.typeList) continue
            val abilityIid = ann.affectedIdsList.firstOrNull() ?: continue
            aidIids.add(abilityIid)
            val expected = aicAffectorByAbilityIid[abilityIid] ?: continue
            if (ann.affectorId != expected) {
                record(
                    gsm.gameStateId,
                    "aid_affector",
                    "AID affectorId=${ann.affectorId} for ability=$abilityIid does not match " +
                        "earlier AIC affectorId=$expected (gsId=${gsm.gameStateId})",
                )
            }
            aicAffectorByAbilityIid.remove(abilityIid)
        }
        return aidIids
    }

    /**
     * Store each [AnnotationType.AbilityInstanceCreated] in this GSM in
     * the [aicAffectorByAbilityIid] map so that a future AID for the same
     * ability iid can be checked against it.
     *
     * Wired in [process] AFTER [checkAidAffectorConsistency] so same-GSM
     * AIC+AID pairs do not check against themselves. Same-GSM AIC entries
     * are skipped via [aidIidsThisGsm] — storing them would leak the
     * entry indefinitely because no future AID will arrive to prune it
     * (mana brackets fire many times per match).
     */
    private fun recordAicAffectorHistory(
        gsm: GameStateMessage,
        aidIidsThisGsm: Set<Int>,
    ) {
        for (ann in gsm.annotationsList) {
            if (AnnotationType.AbilityInstanceCreated !in ann.typeList) continue
            val abilityIid = ann.affectedIdsList.firstOrNull() ?: continue
            if (abilityIid in aidIidsThisGsm) continue
            aicAffectorByAbilityIid[abilityIid] = ann.affectorId
        }
    }

    private fun record(
        gsId: Int,
        check: String,
        message: String,
    ) {
        if (selection.includes(check)) {
            _violations.add(Violation(messageIndex, gsId, check, message))
        }
    }

    /** Ordinary reallocating spell transfers require one ordered identity pair and a final projection. */
    private fun checkZoneTransitionIdentity(gsm: GameStateMessage) {
        val changes = gsm.annotationsList.filter { AnnotationType.ObjectIdChanged in it.typeList }

        fun fail(message: String) = record(gsm.gameStateId, InvariantCheck.ZoneTransitionIdentity.id, message)

        fun checkRetired(id: Int) {
            val liveZones =
                accumulator.zones.values.filter {
                    it.type != ZoneType.Limbo && id in it.objectInstanceIdsList
                }
            if (liveZones.isNotEmpty()) fail("Retired iid=$id remains in live zones ${liveZones.map { it.zoneId }}")
        }
        for (transfer in gsm.annotationsList) {
            if (AnnotationType.ZoneTransfer_af5a !in transfer.typeList) continue
            val source = accumulator.zones[transfer.detailInt(DetailKeys.ZONE_SRC)] ?: continue
            val destination = accumulator.zones[transfer.detailInt(DetailKeys.ZONE_DEST)] ?: continue
            val category =
                transfer.detailsList
                    .firstOrNull { it.key == DetailKeys.CATEGORY }
                    ?.valueStringList
                    ?.firstOrNull()
            if (!isOrdinarySpellTransfer(source.type, destination.type, category)) continue
            if (transfer.affectedIdsCount == 0) fail("ZoneTransfer requires an affected identity")
            for (newId in transfer.affectedIdsList) {
                val pairs = changes.filter { it.detailInt(DetailKeys.NEW_ID) == newId }
                if (pairs.size != 1) {
                    fail("ZoneTransfer iid=$newId requires one ObjectIdChanged pair, found ${pairs.size}")
                    continue
                }
                val change = pairs.single()
                val oldId = change.detailInt(DetailKeys.ORIG_ID)
                if (oldId == 0 || oldId == newId) fail("ObjectIdChanged requires distinct identities: $oldId->$newId")
                if (gsm.annotationsList.indexOf(change) >= gsm.annotationsList.indexOf(transfer)) {
                    fail("ObjectIdChanged $oldId->$newId must precede its ZoneTransfer")
                }
                checkRetired(oldId)
                // A same-frame successor owns the final projection; intermediate IDs may remain in Limbo.
                if (hasSuccessorTransfer(gsm, change, transfer)) {
                    checkRetired(newId)
                    continue
                }
                checkFinalTransitionProjection(gsm.gameStateId, newId, destination)
            }
        }
    }

    private fun hasSuccessorTransfer(
        gsm: GameStateMessage,
        change: AnnotationInfo,
        transfer: AnnotationInfo,
    ): Boolean =
        gsm.annotationsList.any { successor ->
            AnnotationType.ObjectIdChanged in successor.typeList &&
                successor.detailInt(DetailKeys.ORIG_ID) == change.detailInt(DetailKeys.NEW_ID) &&
                gsm.annotationsList.indexOf(successor) > gsm.annotationsList.indexOf(change) &&
                gsm.annotationsList.drop(gsm.annotationsList.indexOf(transfer) + 1).any { later ->
                    AnnotationType.ZoneTransfer_af5a in later.typeList &&
                        successor.detailInt(DetailKeys.NEW_ID) in later.affectedIdsList &&
                        later.detailInt(DetailKeys.ZONE_SRC) == transfer.detailInt(DetailKeys.ZONE_DEST) &&
                        gsm.annotationsList.indexOf(successor) < gsm.annotationsList.indexOf(later)
                }
        }

    private fun isOrdinarySpellTransfer(
        source: ZoneType,
        destination: ZoneType,
        category: String?,
    ): Boolean =
        (source == ZoneType.Hand && destination == ZoneType.Stack && category == TransferCategory.CastSpell.label) ||
            (source == ZoneType.Stack && destination == ZoneType.Graveyard && category == TransferCategory.Resolve.label)

    private fun checkFinalTransitionProjection(
        gsId: Int,
        newId: Int,
        destination: ZoneInfo,
    ) {
        fun fail(message: String) = record(gsId, InvariantCheck.ZoneTransitionIdentity.id, message)
        if (newId !in destination.objectInstanceIdsList) {
            fail("ZoneTransfer iid=$newId missing from destination zone=${destination.zoneId}")
        }
        if (destination.visibility != Visibility.Hidden && destination.visibility != Visibility.Private) {
            val obj = accumulator.objects[newId]
            if (obj == null || obj.zoneId != destination.zoneId) {
                fail("ZoneTransfer iid=$newId missing destination object zone=${destination.zoneId}")
            }
        }
    }

    private fun AnnotationInfo.detailInt(key: String): Int =
        detailsList.firstOrNull { it.key == key }?.let {
            if (it.valueInt32Count > 0) it.getValueInt32(0) else 0
        } ?: 0
}

/**
 * Tracks the turn info, objects and zones that the ordering and transition
 * checks read, applying Full and Diff GSMs as a client would.
 */
class RuntimeAccumulator {
    var turnInfo: TurnInfo? = null
        private set
    val objects = mutableMapOf<Int, GameObjectInfo>()
    val zones = mutableMapOf<Int, ZoneInfo>()

    fun process(gre: GREToClientMessage) {
        if (gre.hasGameStateMessage()) processGameState(gre.gameStateMessage)
    }

    fun seedFull(gsm: GameStateMessage) {
        require(gsm.type == GameStateType.Full) { "seedFull requires Full GSM, got ${gsm.type}" }
        processGameState(gsm)
    }

    private fun processGameState(gs: GameStateMessage) {
        if (gs.type != GameStateType.Diff || gs.update == GameStateUpdate.Undo) turnInfo = null
        if (gs.hasTurnInfo()) turnInfo = gs.turnInfo
        when (gs.type) {
            GameStateType.Full -> {
                objects.clear()
                zones.clear()
                gs.gameObjectsList.forEach { objects[it.instanceId] = it }
                gs.zonesList.forEach { zones[it.zoneId] = it }
            }
            GameStateType.Diff -> {
                gs.diffDeletedInstanceIdsList.forEach { objects.remove(it) }
                gs.gameObjectsList.forEach { objects[it.instanceId] = it }
                gs.zonesList.forEach { zones[it.zoneId] = it }
            }
            else -> {}
        }
    }
}

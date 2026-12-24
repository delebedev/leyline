package leyline.game.annotations

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.game.codes.CounterTypes
import leyline.game.data.KeywordAbilityIds
import leyline.game.event.GameEvent
import leyline.game.mapping.FrameIdResolver
import leyline.game.mapping.PromptIds
import leyline.game.mapping.StateProjectionEnvironment
import leyline.game.snapshot.GsmSnapshot
import leyline.game.snapshot.StackEntry
import leyline.game.state.AbilityExhaustionFacts
import leyline.game.state.ConvokePayment
import leyline.game.state.EffectProjectionFacts
import leyline.game.state.MechanicSourceFacts
import leyline.game.state.ProjectionState
import leyline.game.state.PromptProjectionFacts
import leyline.game.state.SyntheticEffectProjection
import leyline.game.state.TargetSpec
import wotc.mtgo.gre.external.messaging.Messages.Step

/**
 * Bundle of the shared annotation-time resolvers used across the
 * [AnnotationPipeline] spine and (after the port slice) the contributors.
 *
 * Holds the private projection editor, immutable frame snapshot, scoped identities, ordered
 * events, and cut-specific fact values used by annotation resolvers. Call sites
 * can read `ctx.counterAffectorFor(...)` without threading the full projection
 * input. [transferResult] is optional frame context for contributors that need
 * this frame's pre-reallocation identities or zone transfers.
 *
 * The frame-pure helpers ([stackAbilityIid], [keywordCounterResolutionForEvent])
 * are also exposed on the companion for callers that hold only a
 * [FrameIdResolver] / event list (e.g. transfer-model patchers in StateMapper
 * and the test harness).
 */
class AnnotationContext(
    val editor: ProjectionState.Editor,
    val environment: StateProjectionEnvironment,
    val snap: GsmSnapshot,
    val frameIds: FrameIdResolver,
    val events: List<GameEvent>,
    val promptFacts: PromptProjectionFacts = PromptProjectionFacts(),
    val effectFacts: EffectProjectionFacts = EffectProjectionFacts(),
    val mechanicSourceFacts: MechanicSourceFacts = MechanicSourceFacts(),
    val abilityExhaustionFacts: AbilityExhaustionFacts,
    val opponentKnowledge: List<InstanceId> = emptyList(),
    val transferResult: TransferResult? = null,
    /** Step in the previously committed viewer frame. */
    val frameEntryStep: Step? = null,
) {
    /** Private synthetic-effect planner for this tentative projection. */
    internal val effects: SyntheticEffectProjection.Planner get() = editor.effects

    internal val sacrificeManaPlan by lazy(LazyThreadSafetyMode.NONE) {
        SacrificeManaPlan.from(transferResult?.transfers.orEmpty(), events)
    }

    internal val castStackIidsByCard by lazy(LazyThreadSafetyMode.NONE) {
        transferResult
            ?.transfers
            .orEmpty()
            .asSequence()
            .filter { it.category == TransferCategory.CastSpell }
            .mapNotNull { transfer -> transfer.forgeCardId?.let { it to InstanceId(transfer.newId) } }
            .toMap()
    }

    internal fun stackInstanceForCast(cast: GameEvent.SpellCast): InstanceId? =
        if (cast.isAbility && cast.abilityForgeId != 0) {
            InstanceId(stackAbilityIid(cast.abilityForgeId, cast.cardId))
        } else {
            castStackIidsByCard[cast.cardId]
        }

    /** The stack ID a cast or activation names: its staged stack identity, else its card. */
    internal fun castStackIid(cast: GameEvent.SpellCast): InstanceId =
        stackInstanceForCast(cast) ?: cast.stackInstanceId.takeIf { it != 0 }?.let(::InstanceId) ?: frameIds.cardIid(cast.cardId)

    /**
     * Permanents a mana ability sacrificed as its cost (Phyrexian Tower), by that ability's
     * source, for the activations whose bracket reports them: floated mana and a cast's or
     * activation's own payments. Forge names the source and marks the cost on the sacrifice.
     * A source that sacrifices itself (Treasure) is [sacrificeManaBracket]'s instead; a
     * sacrifice with no reporting bracket here keeps its transfer rows.
     */
    internal val manaCostSacrifices: Map<ForgeCardId, List<AppliedTransfer>> by lazy(LazyThreadSafetyMode.NONE) {
        // A cast's payment units a source's own sacrifice claimed get no cast bracket.
        val bracketSources =
            events
                .withIndex()
                .flatMap { (index, ev) ->
                    if (ev !is GameEvent.SpellCast || ev.isTrigger) return@flatMap emptyList()
                    val claimed = sacrificeManaPlan.claimedUnitsByCastEvent[index].orEmpty()
                    ev.manaPayments
                        .withIndex()
                        .filter { !it.value.fromPool && it.index !in claimed }
                        .map { it.value.sourceCardId }
                }.toSet() + events.filterIsInstance<GameEvent.ManaAbilityActivated>().filter { it.floated }.map { it.cardId }
        val transfers = transferResult?.transfers.orEmpty().filter { it.category == TransferCategory.Sacrifice }
        events
            .filterIsInstance<GameEvent.CardSacrificed>()
            .filter { it.costPayment && it.sourceCardId != null && it.sourceCardId != it.cardId && it.sourceCardId in bracketSources }
            .mapNotNull { sac -> transfers.firstOrNull { it.forgeCardId == sac.cardId }?.let { sac.sourceCardId!! to it } }
            .groupBy({ it.first }, { it.second })
    }

    internal fun sacrificeManaBracket(transfer: AppliedTransfer): TransferAnnotations.SacrificeManaBracket? {
        val claim = sacrificeManaPlan.byOriginalInstanceId[transfer.origId]
        if (claim == null) {
            val activation = sacrificeManaPlan.productionBeforePaymentByOriginalInstanceId[transfer.origId] ?: return null
            return TransferAnnotations.SacrificeManaBracket(
                abilityIid = frameIds.manaAbilityIid(activation.cardId),
                seatId = activation.seatId,
                abilityGrpIds = listOf(GrpId(activation.abilityGrpId)),
                tapsSource = checkNotNull(activation.sacrificeTapsSource),
            )
        }
        val source = checkNotNull(transfer.forgeCardId)
        val cast = events[claim.castEventIndex] as GameEvent.SpellCast
        val consumerIid = castStackIid(cast)
        val units = claim.unitIndices.map { IndexedValue(it, cast.manaPayments[it]) }
        val abilityGrpIds =
            units
                .map { (_, unit) ->
                    MechanicSourceProjection.paymentAbilityGrpId(unit) { fid -> MechanicSourceProjection.manaAbilityGrpId(snap, fid) }
                }.distinct()
        return TransferAnnotations.SacrificeManaBracket(
            abilityIid = frameIds.manaAbilityIid(source),
            seatId = units.firstNotNullOfOrNull { it.value.activatingSeat } ?: cast.seatId,
            abilityGrpIds = abilityGrpIds,
            tapsSource = units.any { it.value.tapsSource },
            payment = TransferAnnotations.SacrificeManaPayment(consumerIid, units),
        )
    }

    /**
     * Convoke payments still pending per cast spell this frame, keyed by source
     * card. Feeds mechanic-annotation resolution; the Convoke resolve emission
     * consumes the journal entries separately.
     */
    fun activeConvokePaymentsBySource(): Map<ForgeCardId, List<TransferAnnotations.ConvokePaymentRecord>> =
        events
            .filterIsInstance<GameEvent.SpellCast>()
            .filterNot { it.isAbility }
            .mapNotNull { ev ->
                val payments =
                    promptFacts.convokePayments
                        .firstOrNull { it.key.seatId == ev.seatId && it.sourceForgeCardId == ev.cardId }
                        ?.payments
                        .orEmpty()
                if (payments.isEmpty()) {
                    null
                } else {
                    ev.cardId to payments.map { it.toConvokePaymentRecord() }
                }
            }.toMap()

    private fun ConvokePayment.toConvokePaymentRecord(): TransferAnnotations.ConvokePaymentRecord =
        TransferAnnotations.ConvokePaymentRecord(
            paymentForgeCardId = paymentForgeCardId,
            color = color,
            substitutionGrpId = substitutionGrpId,
            paymentAbilityGrpId = paymentAbilityGrpId,
        )

    /** Affector iid for a `CountersChanged` event, or null when none resolves. */
    fun counterAffectorFor(
        eventIndex: Int,
        ev: GameEvent.CountersChanged,
    ): InstanceId? {
        if (ev.affectorAbilityForgeId != 0 && ev.affectorCardId != null) {
            return InstanceId(stackAbilityIid(ev.affectorAbilityForgeId, ev.affectorCardId))
        }
        val resolved =
            keywordCounterResolutionForEvent(eventIndex, ev, events) { resolved ->
                isCounterAffectingKeywordResolution(resolved) || isCounterAffectingAbilityWordResolution(resolved)
            } ?: return null
        return InstanceId(stackAbilityIid(resolved.abilityForgeId, resolved.cardId))
    }

    private fun isCounterAffectingKeywordResolution(resolved: GameEvent.SpellResolved): Boolean {
        if (resolved.abilityGrpId in counterAffectingKeywordTriggerIds) return true
        val sourceGrpId = snap.boundCards[resolved.cardId]?.snapshot?.grpId ?: return false
        return environment.cardReferences.isBackupAbility(sourceGrpId, resolved.abilityGrpId)
    }

    private fun isCounterAffectingAbilityWordResolution(resolved: GameEvent.SpellResolved): Boolean =
        events.filterIsInstance<GameEvent.SpellCast>().any { cast ->
            cast.abilityForgeId == resolved.abilityForgeId &&
                cast.cardId == resolved.cardId &&
                (cast.opusTrigger || cast.voidTrigger)
        }

    /** Affector iid for a `PlayerCountersChanged` event, or null when none resolves. */
    fun playerCounterAffectorFor(
        eventIndex: Int,
        ev: GameEvent.PlayerCountersChanged,
    ): InstanceId? {
        if (CounterTypes.counterTypeId(ev.counterType) == 0) return null
        for (next in events.asSequence().drop(eventIndex + 1)) {
            when (next) {
                is GameEvent.SpellResolved -> return InstanceId(stackAbilityIid(next.abilityForgeId, next.cardId))
                else -> Unit
            }
        }
        return null
    }

    /** Instance-scoped surrogate iid for a stack-resident trigger / activated ability. */
    fun stackAbilityIid(
        forgeAbilityId: Int,
        sourceForgeId: ForgeCardId,
    ): Int = stackAbilityIid(forgeAbilityId, sourceForgeId, frameIds)

    fun stackEntryIid(entry: StackEntry): InstanceId = stackEntryIid(entry, frameIds)

    /** Use the same stack identity as TargetSpec, including abilities whose host stays on the battlefield. */
    fun stackEntryIidByAbilityId(forgeAbilityId: Int?): InstanceId? {
        if (forgeAbilityId == null) return null
        return snap.stack.entries
            .singleOrNull { it.forgeAbilityId == forgeAbilityId }
            ?.let(::stackEntryIid)
    }

    /** Source-card fallback for synthetic events without resolved ability identity. */
    fun abilityGrpIdForSource(cardId: ForgeCardId): Int {
        val bound = snap.boundCards[cardId] ?: return 0
        return bound.snapshot.grpId
    }

    fun targetSpecAbilityGrpId(spec: TargetSpec): Int =
        if (spec.promptId == PromptIds.MUTATE_TARGET) 0 else spec.abilityIdentity?.abilityGrpId ?: 0

    /** Resolve the stack object for a completed non-spell target group. */
    fun targetSpecStackAbilityIid(spec: TargetSpec): InstanceId? {
        val sourceCardId = ForgeCardId(spec.spellForgeCardId)
        val stackEntries = snap.stack.entries.filter { !it.isSpell && it.forgeCardId == sourceCardId }
        stackEntries.singleOrNull { it.forgeAbilityId == spec.forgeAbilityId }?.let { return stackEntryIid(it) }
        if (spec.affectees.any { it.stackAbilityId != null }) {
            // Forge copies an activated ability after payment. Before that point a different
            // activation of the same ability can already be targeting another stack object.
            val admitted =
                events.filterIsInstance<GameEvent.SpellCast>().singleOrNull {
                    it.isAbility && !it.isTrigger && it.cardId == sourceCardId && it.rootAbilityForgeId == spec.forgeAbilityId
                } ?: return null
            return stackEntries.singleOrNull { it.forgeAbilityId == admitted.abilityForgeId }?.let(::stackEntryIid)
        }
        val abilityGrpId = targetSpecAbilityGrpId(spec)
        val stackEntry =
            stackEntries.firstOrNull { abilityGrpId != 0 && it.grpId == abilityGrpId }
                ?: stackEntries.singleOrNull()
        val resolvedEvents =
            events
                .filterIsInstance<GameEvent.SpellResolved>()
                .filter { it.cardId == sourceCardId }
        val resolvedEvent =
            resolvedEvents.lastOrNull { spec.forgeAbilityId != 0 && it.abilityForgeId == spec.forgeAbilityId }
                ?: resolvedEvents.lastOrNull { abilityGrpId == 0 || it.abilityGrpId == abilityGrpId }
        val stackForgeAbilityId = stackEntry?.forgeAbilityId ?: resolvedEvent?.abilityForgeId ?: spec.forgeAbilityId
        return frameIds.triggerStackAbilityIid(stackForgeAbilityId)
    }

    companion object {
        private val counterAffectingKeywordTriggerIds =
            setOf(KeywordAbilityIds.BACKUP, KeywordAbilityIds.MENTOR, KeywordAbilityIds.TRAINING)

        /**
         * SA-id-keyed surrogate iid for a stack-resident trigger or activated
         * ability, with source-card fallback when the collector didn't surface
         * the SA id (defensive 0). Both lifecycle paths share this minter so a
         * single AB iid threads through Created → ZoneTransfer affector → Deleted.
         */
        fun stackAbilityIid(
            forgeAbilityId: Int,
            sourceForgeId: ForgeCardId,
            frameIds: FrameIdResolver,
        ): Int =
            if (forgeAbilityId != 0) {
                frameIds.triggerStackAbilityIid(forgeAbilityId).value
            } else {
                frameIds.stackAbilityIid(sourceForgeId).value
            }

        /** Instance id of a stack object: the spell's card, or the ability's surrogate. */
        fun stackEntryIid(
            entry: StackEntry,
            frameIds: FrameIdResolver,
        ): InstanceId =
            if (entry.isSpell) {
                frameIds.cardIid(entry.forgeCardId)
            } else {
                InstanceId(stackAbilityIid(entry.forgeAbilityId, entry.forgeCardId, frameIds))
            }

        fun keywordCounterResolutionForEvent(
            eventIndex: Int,
            ev: GameEvent.CountersChanged,
            events: List<GameEvent>,
            isCounterAffectingResolution: (GameEvent.SpellResolved) -> Boolean = { resolved ->
                resolved.abilityGrpId in counterAffectingKeywordTriggerIds
            },
        ): GameEvent.SpellResolved? {
            if (ev.counterType != "P1P1" && ev.counterType != "+1/+1") return null
            for (next in events.asSequence().drop(eventIndex + 1)) {
                when {
                    next is GameEvent.CountersChanged -> return null
                    next is GameEvent.SpellResolved -> {
                        if (next.isTrigger && isCounterAffectingResolution(next)) {
                            return next
                        }
                        return null
                    }
                }
            }
            return null
        }
    }
}

internal fun GameEvent.SpellCast.isParadigmDelayedTrigger(): Boolean =
    isTrigger && abilityGrpId == KeywordAbilityIds.PARADIGM_DELAYED_TRIGGER

internal fun GameEvent.SpellResolved.isParadigmDelayedTrigger(): Boolean =
    isTrigger && abilityGrpId == KeywordAbilityIds.PARADIGM_DELAYED_TRIGGER

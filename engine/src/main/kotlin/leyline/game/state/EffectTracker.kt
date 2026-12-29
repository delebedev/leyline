package leyline.game.state

import leyline.bridge.types.ForgeCardId
import leyline.game.codes.KeywordGrpIds
import leyline.game.snapshot.RoomState
import kotlin.collections.iterator

/**
 * Tracks synthetic effect IDs and active P/T modifier state for the
 * LayeredEffect annotation lifecycle.
 *
 * Each continuous effect (Prowess buff, Giant Growth, lord anthem) gets a
 * synthetic ID in the 7000+ range. The client tracks effects by this ID
 * across GSMs and expects Created→Persistent→Destroyed lifecycle.
 *
 * Fingerprint: (cardInstanceId, timestamp, staticAbilityId) from Forge's
 * boost tables uniquely identifies an effect across GSMs.
 *
 * Source attribution is creation metadata, not lifecycle identity. A matching
 * fingerprint keeps its original source ability or affector until destruction;
 * later observations do not refresh an already-active effect.
 *
 * A tracker is private to one projection planner. Its frozen value is committed
 * atomically with the matching identity and reveal transitions.
 */
class EffectTracker {
    companion object {
        /** Protocol starts effect IDs at 7002 (7000-7001 possibly reserved). */
        const val INITIAL_EFFECT_ID = 7002
    }

    data class BoostEntry(
        val timestamp: Long,
        val staticId: Long,
        val power: Int,
        val toughness: Int,
        val sourceAbilityGrpId: Int? = null,
        val sourceForgeCardId: ForgeCardId? = null,
    )

    data class EffectFingerprint(
        val cardInstanceId: Int,
        val timestamp: Long,
        val staticId: Long,
        val sourceForgeCardId: ForgeCardId? = null,
    )

    data class TrackedEffect(
        val syntheticId: Int,
        val fingerprint: EffectFingerprint,
        val powerDelta: Int,
        val toughnessDelta: Int,
        val sourceAbilityGrpId: Int? = null,
        val sourceForgeCardId: ForgeCardId? = null,
        val affectedCardInstanceIds: List<Int> = listOf(fingerprint.cardInstanceId),
        /** The identity was introduced while its static ability did not apply; see [DormantStatic]. */
        val introducedEarlier: Boolean = false,
    ) {
        val cardInstanceId: Int get() = affectedCardInstanceIds.firstOrNull() ?: fingerprint.cardInstanceId
    }

    data class DiffResult(
        val created: List<TrackedEffect>,
        val destroyed: List<TrackedEffect>,
        /** Identities introduced for statics that do not apply yet; no persistent row names them. */
        val introduced: List<TrackedEffect> = emptyList(),
    )

    /** A P/T static on the battlefield that reads its host's solved state, and whether it applies. */
    data class PtStatic(
        val sourceForgeCardId: ForgeCardId,
        val staticId: Long,
        val applies: Boolean,
    ) {
        val key: DormantStatic get() = DormantStatic(sourceForgeCardId, staticId)
    }

    /**
     * A P/T static whose identity was introduced while its condition did not hold.
     * The persistent row reuses it once the condition holds
     * (`protocol: LayeredEffectCreated.dormant-static`).
     */
    data class DormantStatic(
        val sourceForgeCardId: ForgeCardId,
        val staticId: Long,
    )

    // --- Keyword tracking ---

    data class KeywordEntry(
        val timestamp: Long,
        val staticId: Long,
        val keyword: String,
        val affectorForgeCardId: ForgeCardId? = null,
        val abilityGrpId: Int? = null,
        val counterType: Int = 0,
        /** The recipient's `uniqueAbilities` slot of a tracked grant; null before the grant is tracked. */
        val uniqueAbilityId: Int? = null,
        val dynamic: DynamicKeyword? = null,
    ) {
        val resolvedAbilityGrpId: Int? get() = abilityGrpId ?: KeywordGrpIds.forKeyword(keyword)

        fun fingerprint(cardIid: Int) = KeywordFingerprint(cardIid, timestamp, staticId, keyword, abilityGrpId.takeIf { dynamic != null })
    }

    data class KeywordFingerprint(
        val cardInstanceId: Int,
        val timestamp: Long,
        val staticId: Long,
        val keyword: String,
        val dynamicId: Int? = null,
    )

    data class TrackedKeywordEffect(
        val syntheticId: Int,
        val fingerprint: KeywordFingerprint,
        val keyword: String,
        val affectorForgeCardId: ForgeCardId? = null,
        val abilityGrpId: Int? = null,
        /** The keyword counter type granting this keyword, or 0 when an effect grants it. */
        val counterType: Int = 0,
        /** The recipient's `uniqueAbilities` slot for the granted keyword, shared by its object and its grant row. */
        val uniqueAbilityId: Int = 0,
        val dynamic: DynamicKeyword? = null,
    ) {
        val cardInstanceId: Int get() = fingerprint.cardInstanceId
    }

    data class KeywordDiffResult(
        val created: List<TrackedKeywordEffect>,
        val destroyed: List<TrackedKeywordEffect>,
    )

    data class GrantedAbilityEntry(
        val timestamp: Long,
        val staticId: Long,
        val abilityGrpId: Int,
        val uniqueAbilityId: Int,
        val sourceForgeCardId: ForgeCardId? = null,
        val originalForgeCardId: ForgeCardId? = null,
        val isMana: Boolean = false,
    )

    data class GrantedAbilityFingerprint(
        val cardInstanceId: Int,
        val timestamp: Long,
        val staticId: Long,
        val abilityGrpId: Int,
        val sourceForgeCardId: ForgeCardId?,
        val uniqueAbilityId: Int,
    )

    data class TrackedGrantedAbility(
        val syntheticId: Int,
        val fingerprint: GrantedAbilityFingerprint,
        val abilityGrpId: Int,
        val uniqueAbilityId: Int,
        val sourceForgeCardId: ForgeCardId? = null,
        val originalForgeCardId: ForgeCardId? = null,
        val isMana: Boolean = false,
    ) {
        val cardInstanceId: Int get() = fingerprint.cardInstanceId
    }

    data class GrantedAbilityDiffResult(
        val created: List<TrackedGrantedAbility>,
        val destroyed: List<TrackedGrantedAbility>,
    )

    // --- Ability removal tracking ---

    /** One ability-removing effect observed on a permanent; [removedAbilityGrpIds] is null for "all". */
    data class RemovalEntry(
        val timestamp: Long,
        val staticId: Long,
        val removedAbilityGrpIds: List<Int>?,
        val sourceForgeCardId: ForgeCardId? = null,
        val door: RoomState.Door? = null,
    )

    /** Removal identity. [removedAbilityGrpIds] is part of it, so a changed payload retires and replaces the effect. */
    data class RemovalFingerprint(
        val cardInstanceId: Int,
        val timestamp: Long,
        val staticId: Long,
        val removedAbilityGrpIds: List<Int>? = null,
        val door: RoomState.Door? = null,
    )

    data class TrackedRemoval(
        val syntheticId: Int,
        val fingerprint: RemovalFingerprint,
        val removedAbilityGrpIds: List<Int>?,
        val sourceForgeCardId: ForgeCardId? = null,
    ) {
        val cardInstanceId: Int get() = fingerprint.cardInstanceId
    }

    data class RemovalDiffResult(
        val created: List<TrackedRemoval>,
        val destroyed: List<TrackedRemoval>,
    )

    private data class LifecycleDiff<T>(
        val created: List<T>,
        val destroyed: List<T>,
    )

    /** Whether init effects have been emitted for this game. */
    private var initEmitted = false

    private var nextId = INITIAL_EFFECT_ID
    private val activeEffects = mutableMapOf<EffectFingerprint, TrackedEffect>()
    private val activeKeywordEffects = mutableMapOf<KeywordFingerprint, TrackedKeywordEffect>()
    private val activeGrantedAbilities = mutableMapOf<GrantedAbilityFingerprint, TrackedGrantedAbility>()
    private val activeRemovals = mutableMapOf<RemovalFingerprint, TrackedRemoval>()
    private val dormantStatics = linkedMapOf<DormantStatic, TrackedEffect>()
    private val seenPtStatics = mutableSetOf<DormantStatic>()

    data class State(
        val initEmitted: Boolean,
        val nextId: Int,
        val activeEffects: Map<EffectFingerprint, TrackedEffect>,
        val activeKeywordEffects: Map<KeywordFingerprint, TrackedKeywordEffect>,
        val activeGrantedAbilities: Map<GrantedAbilityFingerprint, TrackedGrantedAbility>,
        val activeRemovals: Map<RemovalFingerprint, TrackedRemoval> = emptyMap(),
        val dormantStatics: Map<DormantStatic, TrackedEffect> = emptyMap(),
        val seenPtStatics: Set<DormantStatic> = emptySet(),
    ) {
        /** Committed keyword grants on [cardInstanceId], in lifecycle order. */
        fun keywordGrantsFor(cardInstanceId: Int): List<KeywordEntry> =
            activeKeywordEffects.values
                .filter { it.cardInstanceId == cardInstanceId }
                .map {
                    KeywordEntry(
                        it.fingerprint.timestamp,
                        it.fingerprint.staticId,
                        it.keyword,
                        it.affectorForgeCardId,
                        it.abilityGrpId,
                        uniqueAbilityId = it.uniqueAbilityId,
                        dynamic = it.dynamic,
                    )
                }

        /** Committed generated activated abilities on [cardInstanceId], in lifecycle order. */
        fun grantedAbilitiesFor(cardInstanceId: Int): List<TrackedGrantedAbility> =
            activeGrantedAbilities.values.filter { it.cardInstanceId == cardInstanceId }
    }

    /** Complete value state owned by a projection transition. */
    internal fun freeze(): State =
        State(
            initEmitted = initEmitted,
            nextId = nextId,
            activeEffects = activeEffects.toMap(),
            activeKeywordEffects = activeKeywordEffects.toMap(),
            activeGrantedAbilities = activeGrantedAbilities.toMap(),
            activeRemovals = activeRemovals.toMap(),
            dormantStatics = dormantStatics.toMap(),
            seenPtStatics = seenPtStatics.toSet(),
        )

    /** Build a private planner from a previously committed value. */
    internal fun load(state: State) {
        initEmitted = state.initEmitted
        nextId = state.nextId
        activeEffects.clear()
        activeEffects.putAll(state.activeEffects)
        activeKeywordEffects.clear()
        activeKeywordEffects.putAll(state.activeKeywordEffects)
        activeGrantedAbilities.clear()
        activeGrantedAbilities.putAll(state.activeGrantedAbilities)
        activeRemovals.clear()
        activeRemovals.putAll(state.activeRemovals)
        dormantStatics.clear()
        dormantStatics.putAll(state.dormantStatics)
        seenPtStatics.clear()
        seenPtStatics.addAll(state.seenPtStatics)
    }

    /** Allocate the next monotonic synthetic effect ID. */
    fun nextEffectId(): Int = nextId++

    /**
     * Diff current boost table against previously tracked state.
     * Returns created/destroyed effects — callers use this to emit
     * LayeredEffectCreated / LayeredEffectDestroyed annotations.
     *
     * A source-wide boost whose static was dormant earlier takes the identity
     * introduced then. A [ptStatics] entry first seen on the battlefield while it
     * does not apply gets an identity in [DiffResult.introduced]; one that stops
     * applying later gets none. A dormant identity whose static leaves the
     * battlefield unapplied is returned in [DiffResult.destroyed].
     */
    fun diffBoosts(
        currentBoosts: Map<Int, List<BoostEntry>>,
        ptStatics: List<PtStatic> = emptyList(),
    ): DiffResult {
        val diff =
            diffLifecycle(
                currentByCard = groupedBoosts(currentBoosts),
                active = activeEffects,
                fingerprintOf = { cardIid, entry ->
                    EffectFingerprint(cardIid, entry.timestamp, entry.staticId, entry.sourceForgeCardId)
                },
                createTracked = { fp, entry ->
                    val earlier =
                        entry.sourceForgeCardId?.let { source -> dormantStatics.remove(DormantStatic(source, entry.staticId)) }
                    TrackedEffect(
                        earlier?.syntheticId ?: nextEffectId(),
                        fp,
                        entry.power,
                        entry.toughness,
                        entry.sourceAbilityGrpId,
                        entry.sourceForgeCardId,
                        if (fp.cardInstanceId == 0) groupedTargets(currentBoosts, entry) else listOf(fp.cardInstanceId),
                        introducedEarlier = earlier != null,
                    )
                },
            )
        val present = ptStatics.mapTo(mutableSetOf()) { it.key }
        val lapsed = dormantStatics.keys.filter { it !in present }.mapNotNull(dormantStatics::remove)
        val introduced = introduceDormant(ptStatics)
        seenPtStatics.retainAll(present)
        seenPtStatics.addAll(present)
        return DiffResult(diff.created, diff.destroyed + lapsed, introduced)
    }

    /** Identities for statics first seen on the battlefield that do not apply yet; one that lapses later gets none. */
    private fun introduceDormant(ptStatics: List<PtStatic>): List<TrackedEffect> =
        ptStatics
            .filterNot { it.applies }
            .map { it.key }
            .distinct()
            .filter { it !in seenPtStatics }
            .map { static ->
                TrackedEffect(
                    syntheticId = nextEffectId(),
                    fingerprint = EffectFingerprint(0, 0L, static.staticId, static.sourceForgeCardId),
                    powerDelta = 0,
                    toughnessDelta = 0,
                    sourceForgeCardId = static.sourceForgeCardId,
                    affectedCardInstanceIds = emptyList(),
                ).also { dormantStatics[static] = it }
            }

    private fun groupedBoosts(currentBoosts: Map<Int, List<BoostEntry>>): Map<Int, List<BoostEntry>> {
        val grouped = linkedMapOf<Int, MutableList<BoostEntry>>()
        for ((cardIid, entries) in currentBoosts) {
            for (entry in entries) {
                val key = if (entry.sourceForgeCardId == null) cardIid else 0
                grouped.getOrPut(key) { mutableListOf() }.add(entry)
            }
        }
        return grouped
    }

    private fun groupedTargets(
        currentBoosts: Map<Int, List<BoostEntry>>,
        entry: BoostEntry,
    ): List<Int> =
        currentBoosts
            .filterValues { entries ->
                entries.any {
                    it.timestamp == entry.timestamp &&
                        it.staticId == entry.staticId &&
                        it.sourceForgeCardId == entry.sourceForgeCardId
                }
            }.keys
            .toList()

    /**
     * Diff current keyword grants against previously tracked state.
     * Returns created/destroyed keyword effects for LayeredEffectCreated /
     * LayeredEffectDestroyed + AddAbility pAnn emission.
     */
    fun diffKeywords(currentKeywords: Map<Int, List<KeywordEntry>>): KeywordDiffResult {
        val diff =
            diffLifecycle(
                currentByCard = currentKeywords,
                active = activeKeywordEffects,
                fingerprintOf = { cardIid, entry -> entry.fingerprint(cardIid) },
                createTracked = { fp, entry ->
                    val syntheticId = nextEffectId()
                    TrackedKeywordEffect(
                        syntheticId,
                        fp,
                        entry.keyword,
                        entry.affectorForgeCardId,
                        entry.resolvedAbilityGrpId,
                        entry.counterType,
                        uniqueAbilityId = nextEffectId(),
                        dynamic = entry.dynamic,
                    )
                },
            )
        // protocol: Counter.keyword-grant
        // Forge restarts a keyword counter's effect when another counter arrives; the grant keeps its slot.
        val created =
            diff.created.map { effect ->
                val restarted =
                    diff.destroyed.firstOrNull {
                        effect.counterType != 0 &&
                            it.counterType == effect.counterType &&
                            it.cardInstanceId == effect.cardInstanceId &&
                            it.keyword == effect.keyword
                    } ?: return@map effect
                effect.copy(uniqueAbilityId = restarted.uniqueAbilityId).also { activeKeywordEffects[it.fingerprint] = it }
            }
        return KeywordDiffResult(created, diff.destroyed)
    }

    internal fun activeKeywordEffects(): List<TrackedKeywordEffect> = activeKeywordEffects.values.toList()

    /** [current] keyword grants with the `uniqueAbilities` slot of each tracked grant. */
    fun withKeywordSlots(current: Map<Int, List<KeywordEntry>>): Map<Int, List<KeywordEntry>> =
        current.mapValues { (cardIid, entries) ->
            entries.map { entry ->
                val fingerprint = entry.fingerprint(cardIid)
                entry.copy(uniqueAbilityId = activeKeywordEffects[fingerprint]?.uniqueAbilityId)
            }
        }

    /** Diff the abilities supplied by effects. */
    fun diffGrantedAbilities(currentAbilities: Map<Int, List<GrantedAbilityEntry>>): GrantedAbilityDiffResult {
        val diff =
            diffLifecycle(
                currentByCard = currentAbilities,
                active = activeGrantedAbilities,
                fingerprintOf = { cardIid, entry ->
                    GrantedAbilityFingerprint(
                        cardIid,
                        entry.timestamp,
                        entry.staticId,
                        entry.abilityGrpId,
                        entry.sourceForgeCardId,
                        entry.uniqueAbilityId,
                    )
                },
                createTracked = { fp, entry ->
                    TrackedGrantedAbility(
                        syntheticId = nextEffectId(),
                        fingerprint = fp,
                        abilityGrpId = entry.abilityGrpId,
                        uniqueAbilityId = entry.uniqueAbilityId,
                        sourceForgeCardId = entry.sourceForgeCardId,
                        originalForgeCardId = entry.originalForgeCardId,
                        isMana = entry.isMana,
                    )
                },
            )
        return GrantedAbilityDiffResult(diff.created, diff.destroyed)
    }

    /**
     * Diff ability-removing effects per affected permanent. A permanent leaving the battlefield drops its
     * entries, which destroys the tracked removal.
     */
    fun diffAbilityRemovals(currentRemovals: Map<Int, List<RemovalEntry>>): RemovalDiffResult {
        val diff =
            diffLifecycle(
                currentByCard = currentRemovals,
                active = activeRemovals,
                fingerprintOf = {
                    cardIid,
                    entry,
                    ->
                    RemovalFingerprint(cardIid, entry.timestamp, entry.staticId, entry.removedAbilityGrpIds, entry.door)
                },
                createTracked = { fp, entry ->
                    TrackedRemoval(nextEffectId(), fp, entry.removedAbilityGrpIds, entry.sourceForgeCardId)
                },
            )
        return RemovalDiffResult(diff.created, diff.destroyed)
    }

    fun activeGrantedAbilities(): List<TrackedGrantedAbility> = activeGrantedAbilities.values.toList()

    private fun <Entry, Fingerprint, Tracked> diffLifecycle(
        currentByCard: Map<Int, List<Entry>>,
        active: MutableMap<Fingerprint, Tracked>,
        fingerprintOf: (cardInstanceId: Int, entry: Entry) -> Fingerprint,
        createTracked: (Fingerprint, Entry) -> Tracked,
    ): LifecycleDiff<Tracked> {
        val current = mutableMapOf<Fingerprint, Entry>()
        for ((cardIid, entries) in currentByCard) {
            for (entry in entries) {
                current[fingerprintOf(cardIid, entry)] = entry
            }
        }

        val destroyed = mutableListOf<Tracked>()
        val toRemove = mutableListOf<Fingerprint>()
        for ((fp, tracked) in active) {
            if (fp !in current) {
                destroyed.add(tracked)
                toRemove.add(fp)
            }
        }
        for (fp in toRemove) active.remove(fp)

        val created = mutableListOf<Tracked>()
        for ((fp, entry) in current) {
            if (fp !in active) {
                val tracked = createTracked(fp, entry)
                active[fp] = tracked
                created.add(tracked)
            }
        }

        return LifecycleDiff(created, destroyed)
    }

    /**
     * Emit the 3 game-initialization effects (7002-7004) expected by the client
     * — created and immediately destroyed at gsId=1.
     *
     * Purpose unclear — possibly game-rule initialization bookkeeping. The client
     * may use the starting counter value (7004) as a baseline. We replicate to
     * stay safe.
     *
     * Call once during the first Full GSM build.
     */
    private fun emitInitEffects(): DiffResult {
        val effects =
            (0 until 3).map { i ->
                TrackedEffect(
                    syntheticId = nextEffectId(),
                    fingerprint = EffectFingerprint(cardInstanceId = 0, timestamp = 0L, staticId = i.toLong()),
                    powerDelta = 0,
                    toughnessDelta = 0,
                )
            }
        // Created and immediately destroyed — not tracked in activeEffects
        return DiffResult(created = effects, destroyed = effects)
    }

    /** Emit init effects if not yet emitted. Returns empty diff if already done. */
    fun emitInitEffectsOnce(): DiffResult {
        if (initEmitted) return DiffResult(emptyList(), emptyList())
        initEmitted = true
        return emitInitEffects()
    }

    /** Full reset — puzzle hot-swap. */
    fun resetAll() {
        nextId = INITIAL_EFFECT_ID
        activeEffects.clear()
        activeKeywordEffects.clear()
        activeGrantedAbilities.clear()
        activeRemovals.clear()
        dormantStatics.clear()
        seenPtStatics.clear()
        initEmitted = false
    }
}

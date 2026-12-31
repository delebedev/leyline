package leyline.game.annotations

import leyline.bridge.CompanionAction
import leyline.bridge.types.EffectId
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.game.codes.CounterTypes
import leyline.game.codes.KeywordQualifications
import leyline.game.event.AttachmentTarget
import leyline.game.event.GameEvent
import leyline.game.event.Zone
import leyline.game.state.EffectProjectionFacts.LegacyControlObservation
import leyline.game.state.EffectTracker
import leyline.game.state.LegacyControlLayer
import leyline.game.state.PersistentAnnotationKind
import leyline.game.state.QualificationKind
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import kotlin.collections.iterator

/**
 * Result of mechanic annotation generation.
 *
 * Three persistent slots:
 *  - [persistent]: mixed-kind list (Counter + Attachment + DisplayCardUnderCard +
 *    ControllerChangedEffect) in event order. Kept as a flat list because
 *    [leyline.game.state.CounterKind] rows and the cleanup-tracked rows must
 *    interleave through step 3a's id allocator in
 *    [leyline.game.state.PersistentAnnotationStore.computeBatch].
 *  - [perKindPersistent]: per-registry-kind full-replacement set, keyed on
 *    [PersistentAnnotationKind]. Producers populate one entry per kind they emit;
 *    `computeBatch` dispatches via [leyline.game.state.PersistentAnnotationKinds.upsertable].
 *    Adding a new persistent kind is one row in the registry plus the producer
 *    wiring — no new field here.
 *  - Cross-kind cleanup signals ([detachedForgeCardIds], [exileSourceLeftPlayForgeCardIds],
 *    [controllerRevertedForgeCardIds]) drive steps 4-6 and don't fit either slot.
 */
data class MechanicAnnotationResult(
    val transient: List<AnnotationInfo>,
    val persistent: List<AnnotationInfo>,
    /** Per-registry-kind persistent annotations — full-replacement set this GSM, keyed
     *  by [PersistentAnnotationKind]. Consumed by
     *  [leyline.game.state.PersistentAnnotationStore.computeBatch]. */
    val perKindPersistent: Map<PersistentAnnotationKind, List<AnnotationInfo>> = emptyMap(),
    /** Forge card IDs of auras/equipment that were detached this GSM. */
    val detachedForgeCardIds: List<ForgeCardId> = emptyList(),
    /** Forge card IDs of permanents that left the battlefield this GSM.
     *  Used by [leyline.game.state.PersistentAnnotationStore.computeBatch] to clean up
     *  [AnnotationType.DisplayCardUnderCard] persistent annotations. */
    val exileSourceLeftPlayForgeCardIds: List<ForgeCardId> = emptyList(),
    /** Controller-change effects created this GSM (for persistent tracking). */
    val controllerChangedEffects: List<ControllerChangedEffect> = emptyList(),
    /** Forge card IDs of permanents whose control reverted this GSM. */
    val controllerRevertedForgeCardIds: List<ForgeCardId> = emptyList(),
) {
    /** Tracks an active controller-change effect for persistent annotation lifecycle. */
    data class ControllerChangedEffect(
        val forgeCardId: ForgeCardId,
        val effectId: Int,
        val affectorInstanceId: Int,
        val stolenInstanceId: Int,
        val controller: SeatId,
        val observation: LegacyControlObservation? = null,
    )
}

/**
 * Stages 4–5 of the annotation pipeline: mechanic events + layered effect lifecycle.
 *
 * Stage 4: counters, shuffle, scry, surveil, tokens, attachments, controller change, etc.
 * Stage 5: LayeredEffect P/T boosts + keyword grants from [EffectTracker].
 *
 * Pure functions — no shared mutable state.
 */
@Suppress("ElseCaseInsteadOfExhaustiveWhen", "MemberNameEqualsClassName")
object MechanicAnnotations {
    private val log = LoggerFactory.getLogger(MechanicAnnotations::class.java)

    /**
     * Stage 4: Generate standalone annotations for mechanic events (Group B + A+).
     *
     * These are NOT zone-transfer annotations — they appear alongside zone transfers
     * in the same GSM. Processes events that Stage 1-2 ignore: counters, shuffle,
     * scry, surveil, token creation, attachments.
     *
     * **Pure function** — uses [idResolver] to map forgeCardId → instanceId.
     * Returns [MechanicAnnotationResult] with both transient and persistent annotations.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList")
    fun mechanicAnnotations(
        events: List<GameEvent>,
        bracketTapForgeCardIds: Set<ForgeCardId> = emptySet(),
        preEmittedTapEventIndices: Set<Int> = emptySet(),
        idResolver: (ForgeCardId) -> InstanceId,
        effectIdAllocator: () -> EffectId = { EffectId(0) },
        legacyControlLayers: Map<ForgeCardId, LegacyControlLayer> = emptyMap(),
        sourcedControlCards: Set<ForgeCardId> = emptySet(),
        releasedSourcedControlCards: Set<ForgeCardId> = emptySet(),
        legacyControl: LegacyControlContinuity = LegacyControlContinuity(),
        manaAbilityGrpIdResolver: (ForgeCardId) -> GrpId = { GrpId(0) },
        counterIdsResolver: (Int, GameEvent.CountersChanged) -> Pair<InstanceId, InstanceId?> = { _, ev -> idResolver(ev.cardId) to null },
        damageCounterLossEvents: Set<Int> = emptySet(),
        playerCounterAffectorResolver: (Int, GameEvent.PlayerCountersChanged) -> InstanceId? = { _, _ -> null },
        tapSubjectResolver: (GameEvent.CardTapped, InstanceId) -> InstanceId? = { _, _ -> null },
        tapAffectorResolver: (Int, GameEvent.CardTapped) -> InstanceId? = { _, _ -> null },
        shuffleAffectorResolver: (Int, GameEvent.LibraryShuffled) -> InstanceId? = { _, _ -> null },
        tokenAffectorResolver: (GameEvent.TokenCreated) -> InstanceId? = { null },
        stackInstanceResolver: (GameEvent.SpellCast) -> InstanceId? = { null },
        castSpellTransferCardIds: Set<ForgeCardId> = emptySet(),
        convokePaymentsBySource: Map<ForgeCardId, List<TransferAnnotations.ConvokePaymentRecord>> = emptyMap(),
        sacrificePaymentUnitsByCastEvent: Map<Int, Set<Int>> = emptyMap(),
        manaCostSacrifices: Map<ForgeCardId, List<AppliedTransfer>> = emptyMap(),
        delayedTriggerHolderResolver: (ForgeCardId) -> InstanceId? = { null },
        hasExileReturn: (source: ForgeCardId, affected: ForgeCardId) -> Boolean = { _, _ -> false },
        isExiled: (ForgeCardId) -> Boolean = { true },
        ptRowCardIids: Set<Int> = emptySet(),
        ptModCardIids: Set<Int> = emptySet(),
    ): MechanicAnnotationResult {
        val annotations = mutableListOf<AnnotationInfo>()
        val persistent = mutableListOf<AnnotationInfo>()
        val qualificationPersistent = mutableListOf<AnnotationInfo>()
        val detachedForgeCardIds = mutableListOf<ForgeCardId>()
        val exileSourceLeftPlayForgeCardIds = mutableListOf<ForgeCardId>()
        val controllerChangedEffects = mutableListOf<MechanicAnnotationResult.ControllerChangedEffect>()
        val controllerRevertedForgeCardIds = legacyControl.retiredLegacyTargets.toMutableSet()
        for ((eventIndex, ev) in events.withIndex()) {
            when (ev) {
                is GameEvent.CountersChanged -> {
                    val delta = ev.newCount - ev.oldCount
                    if (delta == 0) continue
                    val counterType = CounterTypes.counterTypeId(ev.counterType)
                    if (counterType == 0) {
                        log.debug("mechanic: skipped unknown card counter type {} on forge card {}", ev.counterType, ev.cardId.value)
                        continue
                    }
                    val (instanceId, affectorId) = counterIdsResolver(eventIndex, ev)
                    if (delta > 0) {
                        annotations.add(
                            AnnotationBuilder.counterAdded(
                                instanceId,
                                counterType,
                                delta,
                                affectorId = affectorId,
                            ),
                        )
                    } else if (eventIndex !in damageCounterLossEvents) {
                        annotations.add(AnnotationBuilder.counterRemoved(instanceId, counterType, -delta))
                    }
                    persistent.add(AnnotationBuilder.counter(instanceId, counterType, ev.newCount))
                    log.debug("mechanic: counter {} {} on iid={}", if (delta > 0) "added" else "removed", ev.counterType, instanceId.value)
                }
                is GameEvent.PlayerCountersChanged -> {
                    val delta = ev.newCount - ev.oldCount
                    if (delta == 0) continue
                    val counterType = CounterTypes.counterTypeId(ev.counterType)
                    if (counterType == 0) {
                        log.debug("mechanic: skipped unknown player counter type {} on seat={}", ev.counterType, ev.seatId.value)
                        continue
                    }
                    if (delta > 0) {
                        annotations.add(
                            AnnotationBuilder.playerCounterAdded(
                                ev.seatId,
                                counterType,
                                delta,
                                affectorId = playerCounterAffectorResolver(eventIndex, ev),
                            ),
                        )
                    } else {
                        annotations.add(AnnotationBuilder.playerCounterRemoved(ev.seatId, counterType, -delta))
                    }
                    persistent.add(AnnotationBuilder.playerCounter(ev.seatId, counterType, ev.newCount))
                    log.debug("mechanic: player counter {}{} seat={}", if (delta > 0) "+" else "-", ev.counterType, ev.seatId.value)
                }
                is GameEvent.LibraryShuffled -> {
                    annotations.add(AnnotationBuilder.shuffle(ev.seatId, ev.oldIds, ev.newIds, shuffleAffectorResolver(eventIndex, ev)))
                    log.debug("mechanic: shuffle seat={} cards={}", ev.seatId.value, ev.newIds.size)
                }
                is GameEvent.Scry -> {
                    annotations.add(AnnotationBuilder.scry(ev.seatId, ev.topIds, ev.bottomIds))
                    log.debug("mechanic: scry seat={} top={} bottom={}", ev.seatId.value, ev.topIds, ev.bottomIds)
                }
                is GameEvent.Surveil -> {
                    // No result row: the MultistepEffectComplete bracket and the graveyard
                    // ZoneTransfer report a surveil (protocol: Scry.scry-only).
                    log.debug("mechanic: surveil seat={} lib={} gy={}", ev.seatId.value, ev.libraryIds, ev.graveyardIds)
                }
                is GameEvent.TokenCreated -> {
                    val instanceId = idResolver(ev.cardId)
                    val affectorId = tokenAffectorResolver(ev)
                    annotations.add(AnnotationBuilder.tokenCreated(instanceId, affectorId))
                    log.debug("mechanic: tokenCreated iid={} affector={}", instanceId.value, affectorId?.value)
                }
                is GameEvent.TokenDestroyed -> {
                    val instanceId = idResolver(ev.cardId)
                    annotations.add(AnnotationBuilder.tokenDeleted(instanceId))
                    log.debug("mechanic: tokenDeleted iid={}", instanceId.value)
                }
                is GameEvent.CompanionToHand ->
                    annotations.add(
                        AnnotationBuilder.userActionTaken(
                            idResolver(ev.cardId),
                            ev.seatId,
                            ActionType.Special_add3,
                            GrpId(CompanionAction.ABILITY_GRP_ID),
                        ),
                    )
                // A sacrificed source (Treasure) is reported with its zone transfer instead.
                is GameEvent.ManaAbilityActivated ->
                    if (ev.floated && events.none { it is GameEvent.CardSacrificed && it.cardId == ev.cardId }) {
                        annotations.addAll(
                            TransferAnnotations.floatedManaAnnotations(
                                ev,
                                tapsSource = events.any { it is GameEvent.CardTapped && it.cardId == ev.cardId && it.tapped },
                                idResolver,
                                manaAbilityGrpIdResolver,
                                manaCostSacrifices[ev.cardId].orEmpty(),
                            ),
                        )
                    }
                is GameEvent.SpellCast -> {
                    annotations.addAll(
                        TransferAnnotations.castSpellEventAnnotations(
                            ev,
                            idResolver,
                            manaAbilityGrpIdResolver,
                            stackInstanceResolver,
                            convokePaymentsBySource[ev.cardId].orEmpty(),
                            sacrificePaymentUnits = sacrificePaymentUnitsByCastEvent[eventIndex].orEmpty(),
                            costSacrifices = manaCostSacrifices,
                        ),
                    )
                    if (ev.cardId !in castSpellTransferCardIds) {
                        persistent.addAll(
                            TransferAnnotations.castSpellEventPersistentAnnotations(
                                ev,
                                idResolver,
                                stackInstanceResolver,
                            ),
                        )
                    }
                    log.debug(
                        "mechanic: spellCast iid={} payments={} adventure={} altCost={} trigger={}",
                        idResolver(ev.cardId).value,
                        ev.manaPayments.size,
                        ev.isAdventure,
                        ev.altCostAbilityGrpId,
                        ev.isTrigger,
                    )
                }
                is GameEvent.CardTapped -> {
                    if (eventIndex in preEmittedTapEventIndices) continue
                    if (ev.tapped && ev.cardId in bracketTapForgeCardIds) {
                        log.debug("mechanic: bracket owns tap for forgeId={}", ev.cardId)
                    } else {
                        val affector = tapAffectorResolver(eventIndex, ev) ?: ev.affectorCardId?.let(idResolver)
                        val instanceId = affector?.let { tapSubjectResolver(ev, it) } ?: idResolver(ev.cardId)
                        annotations.add(AnnotationBuilder.tappedUntappedPermanent(instanceId, affector ?: instanceId, ev.tapped))
                        log.debug("mechanic: tapped={} iid={}", ev.tapped, instanceId.value)
                    }
                }
                is GameEvent.PowerToughnessChanged -> {
                    val instanceId = idResolver(ev.cardId)
                    // A change carried by a persistent Counter or LayeredEffect row already has its
                    // ModifiedPower/ModifiedToughness co-types there. The bare rows remain for the
                    // changes no persistent row carries yet: set base P/T, CDAs, switches, other counters.
                    if (instanceId.value !in ptRowCardIids) {
                        if (ev.oldPower != ev.newPower) annotations.add(bareModification(AnnotationType.ModifiedPower, instanceId))
                        if (ev.oldToughness != ev.newToughness) {
                            annotations.add(bareModification(AnnotationType.ModifiedToughness, instanceId))
                        }
                    }
                    // P/T modification event for buff animation; a tracked boost emits its own.
                    val powerDelta = ev.newPower - ev.oldPower
                    val toughnessDelta = ev.newToughness - ev.oldToughness
                    if ((powerDelta != 0 || toughnessDelta != 0) && instanceId.value !in ptModCardIids) {
                        annotations.add(AnnotationBuilder.powerToughnessModCreated(instanceId, powerDelta, toughnessDelta))
                    }
                    log.debug(
                        "mechanic: P/T changed iid={} {}/{}→{}/{}",
                        instanceId.value,
                        ev.oldPower,
                        ev.oldToughness,
                        ev.newPower,
                        ev.newToughness,
                    )
                }
                is GameEvent.CardAttached -> {
                    val auraIid = idResolver(ev.cardId)
                    val targetId = ev.target.affectedId(idResolver)
                    annotations.add(AnnotationBuilder.attachmentCreated(auraIid, targetId))
                    persistent.add(AnnotationBuilder.attachment(auraIid, targetId))
                    log.debug("mechanic: attachment aura={} target={}", auraIid.value, targetId)
                }
                is GameEvent.CardDetached -> {
                    val auraIid = idResolver(ev.cardId)
                    val targetIid = (ev.target as? AttachmentTarget.Permanent)?.cardId?.let(idResolver)
                    annotations.add(
                        AnnotationBuilder.removeAttachment(
                            auraIid = auraIid,
                            targetIid = targetIid,
                            invalidatingGrpId = ev.invalidatingAbilityGrpId.takeIf { it != 0 }?.let(::GrpId),
                        ),
                    )
                    detachedForgeCardIds.add(ev.cardId)
                    log.debug("mechanic: removeAttachment aura={}", auraIid.value)
                }
                is GameEvent.CardsRevealed -> Unit
                is GameEvent.RevealProxiesDeleted -> {
                    for (proxyId in ev.proxyInstanceIds) {
                        annotations.add(AnnotationBuilder.revealedCardDeleted(proxyId))
                        log.debug("mechanic: revealedCardDeleted proxyIid={}", proxyId)
                    }
                }
                is GameEvent.CardTransformed -> {
                    // Emit Qualification pAnns for back-face keywords.
                    // Currently only Menace is mapped; table grows as more keywords are observed.
                    if (ev.isBackSide) {
                        val menace = KeywordQualifications.forKeyword("Menace")
                        if (menace != null) {
                            val instanceId = idResolver(ev.cardId)
                            qualificationPersistent.add(
                                AnnotationBuilder.qualification(
                                    affectorId = instanceId,
                                    instanceId = instanceId,
                                    grpId = menace.grpId,
                                    qualificationType = menace.qualificationType,
                                    qualificationSubtype = menace.qualificationSubtype,
                                    sourceParent = instanceId,
                                ),
                            )
                            log.debug("mechanic: Qualification (Menace) on transform iid={}", instanceId.value)
                        }
                    }
                }
                // Track permanents leaving battlefield for DisplayCardUnderCard cleanup.
                // CardExiled is safe to add unconditionally — findExileSourcesLeavingPlay
                // only matches cards that were an exile source (affectorId), not exiled cards.
                is GameEvent.CardDestroyed -> exileSourceLeftPlayForgeCardIds.add(ev.cardId)
                is GameEvent.CardSacrificed -> exileSourceLeftPlayForgeCardIds.add(ev.cardId)
                is GameEvent.CardBounced -> exileSourceLeftPlayForgeCardIds.add(ev.cardId)
                is GameEvent.CardExiled -> {
                    val sourceId = ev.sourceCardId
                    if (sourceId != null && isExiled(ev.cardId)) {
                        val delayedHolder = delayedTriggerHolderResolver(ev.cardId)
                        val sourceIid = delayedHolder ?: idResolver(sourceId)
                        val exiledIid = idResolver(ev.cardId)
                        val temporary = delayedHolder != null || hasExileReturn(sourceId, ev.cardId)
                        persistent.add(
                            AnnotationBuilder.displayCardUnderCard(
                                affectorId = sourceIid,
                                instanceId = exiledIid,
                                temporaryZoneTransfer = if (temporary) 1 else null,
                            ),
                        )
                        log.debug("mechanic: displayCardUnderCard source={} exiled={}", sourceIid.value, exiledIid.value)
                    }
                    exileSourceLeftPlayForgeCardIds.add(ev.cardId)
                }
                is GameEvent.ControllerChanged -> {
                    val quietReturn = ev.cardId in legacyControl.quietReturns
                    val handledBySource = quietReturn || ev.cardId in sourcedControlCards
                    val legacy = legacyControlLayers[ev.cardId]
                    val isRevert =
                        legacy != null &&
                            (
                                !handledBySource ||
                                    quietReturn &&
                                    legacy.controller != ev.newControllerSeatId ||
                                    legacy.endsWithTemporaryLayer(ev, releasedSourcedControlCards)
                            )
                    if (handledBySource && !isRevert) continue
                    val cardIid = idResolver(ev.cardId)

                    if (isRevert) {
                        // Control reverted — signal cleanup of existing CC persistent annotation
                        controllerRevertedForgeCardIds.add(ev.cardId)
                        log.debug(
                            "mechanic: controllerChanged revert iid={} {}->{}",
                            cardIid.value,
                            ev.oldControllerSeatId,
                            ev.newControllerSeatId,
                        )
                    } else {
                        val spellResolved = legacyControlResolution(events, ev)
                        val affectorIid = spellResolved?.let { idResolver(it.cardId) } ?: InstanceId(0)
                        val sourceAbilityGrpId = spellResolved?.abilityGrpId?.takeIf { it != 0 }?.let(::GrpId)
                        val effectId = effectIdAllocator()
                        annotations.add(AnnotationBuilder.layeredEffectCreated(effectId, affectorIid))
                        annotations.add(AnnotationBuilder.controllerChanged(affectorIid, cardIid))
                        persistent.add(
                            AnnotationBuilder.controllerChangedEffect(
                                affectorIid,
                                cardIid,
                                effectId,
                                sourceAbilityGrpId = sourceAbilityGrpId,
                            ),
                        )
                        controllerChangedEffects.add(
                            MechanicAnnotationResult.ControllerChangedEffect(
                                ev.cardId,
                                effectId.value,
                                affectorIid.value,
                                cardIid.value,
                                ev.newControllerSeatId,
                                legacyControl.sourceOf(ev, events, spellResolved?.cardId),
                            ),
                        )
                        log.debug(
                            "mechanic: controllerChanged steal iid={} affector={} effectId={} {}->{}",
                            cardIid.value,
                            affectorIid.value,
                            effectId.value,
                            ev.oldControllerSeatId,
                            ev.newControllerSeatId,
                        )
                    }
                }
                is GameEvent.LegendRuleDeath -> exileSourceLeftPlayForgeCardIds.add(ev.cardId)
                is GameEvent.ZoneChanged -> {
                    if (ev.from == Zone.Battlefield) exileSourceLeftPlayForgeCardIds.add(ev.cardId)
                }
                else -> {} // Remaining zone-transfer events handled in Stages 1-2, combat in Stage 3
            }
        }
        return MechanicAnnotationResult(
            transient = annotations,
            persistent = persistent,
            perKindPersistent =
                if (qualificationPersistent.isNotEmpty()) {
                    mapOf(QualificationKind to qualificationPersistent.toList())
                } else {
                    emptyMap()
                },
            detachedForgeCardIds = detachedForgeCardIds,
            exileSourceLeftPlayForgeCardIds = exileSourceLeftPlayForgeCardIds,
            controllerChangedEffects = controllerChangedEffects,
            controllerRevertedForgeCardIds = controllerRevertedForgeCardIds.toList(),
        )
    }

    /**
     * The frame's last resolution: a triggered or activated ability's grpId, or null for a spell.
     * Effects on permanents that entered the battlefield in the frame are not attributed to it:
     * Forge re-applies perpetual boosts and keywords there with static id 0.
     */
    data class FrameResolution(
        val abilityGrpId: GrpId?,
        val enteredInstanceIds: Set<Int> = emptySet(),
    ) {
        fun created(
            cardInstanceId: Int,
            staticId: Long,
        ): Boolean = staticId == 0L && cardInstanceId !in enteredInstanceIds
    }

    /**
     * Stage 5: Build LayeredEffect lifecycle annotations from [EffectTracker.DiffResult].
     *
     * Pure function — converts diff results to proto annotations.
     * Returns (transient, persistent) matching the pipeline convention.
     *
     * Source attribution is carried by tracked lifecycle values. Forge IDs are
     * mapped to tentative client IDs only when a created annotation is emitted.
     */
    private fun bareModification(
        type: AnnotationType,
        instanceId: InstanceId,
    ): AnnotationInfo =
        AnnotationInfo
            .newBuilder()
            .addType(type)
            .addAffectedIds(instanceId.value)
            .build()

    fun effectAnnotations(
        diff: EffectTracker.DiffResult,
        keywordDiff: EffectTracker.KeywordDiffResult = EffectTracker.KeywordDiffResult(emptyList(), emptyList()),
        grantedAbilityDiff: EffectTracker.GrantedAbilityDiffResult =
            EffectTracker.GrantedAbilityDiffResult(emptyList(), emptyList()),
        grantedAbilitySourceInstanceId: ((ForgeCardId) -> InstanceId)? = null,
        keywordAffectorFallbackForgeCardId: ForgeCardId? = null,
        keywordAffectorInstanceId: ((ForgeCardId) -> InstanceId)? = null,
        boostAffectorResolver: ((EffectTracker.TrackedEffect, GrpId?) -> InstanceId?)? = null,
        uniqueAbilityIdAllocator: (() -> Int)? = null,
        keywordExtraAbilityGrpIds: ((InstanceId, String) -> List<GrpId>)? = null,
        resolution: FrameResolution? = null,
    ): Pair<List<AnnotationInfo>, List<AnnotationInfo>> {
        val hasBoosts = diff.created.isNotEmpty() || diff.destroyed.isNotEmpty() || diff.introduced.isNotEmpty()
        val hasKeywords = keywordDiff.created.isNotEmpty() || keywordDiff.destroyed.isNotEmpty()
        val hasGrantedAbilities = grantedAbilityDiff.created.isNotEmpty() || grantedAbilityDiff.destroyed.isNotEmpty()
        if (!hasBoosts && !hasKeywords && !hasGrantedAbilities) {
            return emptyList<AnnotationInfo>() to emptyList()
        }

        val transient = mutableListOf<AnnotationInfo>()
        val persistent = mutableListOf<AnnotationInfo>()

        addBoostEffectAnnotations(
            transient,
            persistent,
            diff,
            boostAffectorResolver,
            resolution,
        )
        addKeywordEffectAnnotations(
            transient,
            persistent,
            keywordDiff,
            keywordAffectorFallbackForgeCardId,
            keywordAffectorInstanceId,
            uniqueAbilityIdAllocator,
            keywordExtraAbilityGrpIds,
            resolution,
        )
        addGrantedAbilityEffectAnnotations(transient, persistent, grantedAbilityDiff, grantedAbilitySourceInstanceId)

        return transient to persistent
    }

    /**
     * RemoveAbility lifecycle: `LayeredEffectCreated` plus one persistent row per affected permanent, and
     * `LayeredEffectDestroyed` when the removal ends or the permanent leaves.
     * Unlocking only retires the combined row.
     * [attribution] returns the affector and, for a resolving ability, its source ability grpId.
     */
    fun abilityRemovalAnnotations(
        diff: EffectTracker.RemovalDiffResult,
        attribution: (EffectTracker.TrackedRemoval) -> Pair<InstanceId?, GrpId?>,
    ): Pair<List<AnnotationInfo>, List<AnnotationInfo>> {
        val transient = mutableListOf<AnnotationInfo>()
        val persistent =
            diff.created.map { removal ->
                val effectId = EffectId(removal.syntheticId)
                val (affectorId, sourceAbilityGrpId) = attribution(removal)
                transient.add(AnnotationBuilder.layeredEffectCreated(effectId, affectorId))
                AnnotationBuilder.removeAbility(
                    instanceId = InstanceId(removal.cardInstanceId),
                    effectId = effectId,
                    removedAbilityGrpIds = removal.removedAbilityGrpIds,
                    lockedDoor = removal.fingerprint.door != null,
                    affectorId = affectorId,
                    sourceAbilityGrpId = sourceAbilityGrpId,
                )
            }
        for (removal in diff.destroyed.filter { it.fingerprint.door == null }) {
            transient.add(AnnotationBuilder.layeredEffectDestroyed(EffectId(removal.syntheticId)))
        }
        return transient to persistent
    }

    private fun addGrantedAbilityEffectAnnotations(
        transient: MutableList<AnnotationInfo>,
        persistent: MutableList<AnnotationInfo>,
        diff: EffectTracker.GrantedAbilityDiffResult,
        sourceInstanceId: ((ForgeCardId) -> InstanceId)?,
    ) {
        for (effect in diff.created) {
            val affectedId = InstanceId(effect.cardInstanceId)
            val affectorId = effect.sourceForgeCardId?.let { sourceInstanceId?.invoke(it) } ?: affectedId
            // protocol: AddAbility.copied-ability-origin
            val originalId = effect.originalForgeCardId?.let { sourceInstanceId?.invoke(it) } ?: affectorId
            val effectId = EffectId(effect.syntheticId)
            transient.add(AnnotationBuilder.layeredEffectCreated(effectId, affectorId))
            persistent.add(
                AnnotationBuilder.addAbilityLayered(
                    affectedId = affectedId,
                    grpId = GrpId(effect.abilityGrpId),
                    effectId = effectId,
                    uniqueAbilityId = effect.uniqueAbilityId,
                    originalAbilityObjectZcid = originalId.value,
                    affectorId = affectorId,
                ),
            )
        }
        for (effect in diff.destroyed) {
            transient.add(AnnotationBuilder.layeredEffectDestroyed(EffectId(effect.syntheticId)))
        }
    }

    private fun addBoostEffectAnnotations(
        transient: MutableList<AnnotationInfo>,
        persistent: MutableList<AnnotationInfo>,
        diff: EffectTracker.DiffResult,
        boostAffectorResolver: ((EffectTracker.TrackedEffect, GrpId?) -> InstanceId?)?,
        resolution: FrameResolution?,
    ) {
        for (effect in diff.created) {
            // protocol: LayeredEffect.resolving-ability-source
            val sourceAbilityGrpId =
                when {
                    effect.sourceForgeCardId != null -> null
                    resolution?.created(effect.cardInstanceId, effect.fingerprint.staticId) == true -> resolution.abilityGrpId
                    else -> effect.sourceAbilityGrpId?.let(::GrpId)
                }
            val cardIid = InstanceId(effect.cardInstanceId)
            val affectedIids = effect.affectedCardInstanceIds.map(::InstanceId)
            val effectId = EffectId(effect.syntheticId)
            val affectorId = boostAffectorResolver?.invoke(effect, sourceAbilityGrpId) ?: cardIid

            // protocol: LayeredEffectCreated.dormant-static
            if (!effect.introducedEarlier) transient.add(AnnotationBuilder.layeredEffectCreated(effectId, affectorId))
            if (!effect.introducedEarlier && (effect.powerDelta != 0 || effect.toughnessDelta != 0)) {
                for (affectedIid in affectedIids) {
                    transient.add(
                        AnnotationBuilder.powerToughnessModCreated(
                            instanceId = affectedIid,
                            power = effect.powerDelta,
                            toughness = effect.toughnessDelta,
                            affectorId = affectorId,
                        ),
                    )
                }
            }
            persistent.add(
                AnnotationBuilder.layeredEffect(
                    instanceId = cardIid,
                    effectId = effectId,
                    powerDelta = effect.powerDelta,
                    toughnessDelta = effect.toughnessDelta,
                    affectorId = affectorId,
                    sourceAbilityGrpId = sourceAbilityGrpId,
                    affectedInstanceIds = affectedIids,
                ),
            )
        }

        for (effect in diff.introduced) {
            val affectorId = boostAffectorResolver?.invoke(effect, null) ?: InstanceId(0)
            transient.add(AnnotationBuilder.layeredEffectCreated(EffectId(effect.syntheticId), affectorId))
        }
        for (effect in diff.destroyed) {
            transient.add(AnnotationBuilder.layeredEffectDestroyed(EffectId(effect.syntheticId)))
        }
    }

    private fun addKeywordEffectAnnotations(
        transient: MutableList<AnnotationInfo>,
        persistent: MutableList<AnnotationInfo>,
        keywordDiff: EffectTracker.KeywordDiffResult,
        keywordAffectorFallbackForgeCardId: ForgeCardId?,
        keywordAffectorInstanceId: ((ForgeCardId) -> InstanceId)?,
        uniqueAbilityIdAllocator: (() -> Int)?,
        keywordExtraAbilityGrpIds: ((InstanceId, String) -> List<GrpId>)?,
        resolution: FrameResolution?,
    ) {
        if (keywordDiff.created.isNotEmpty() && uniqueAbilityIdAllocator != null) {
            val groups =
                keywordDiff.created
                    .groupBy { Triple(it.keyword, it.fingerprint.timestamp, it.fingerprint.staticId) }
            for (effects in groups.values) {
                val grpId = GrpId(effects.first().abilityGrpId ?: continue)
                if (effects.first().counterType != 0) {
                    addKeywordCounterGrants(transient, persistent, effects, grpId)
                    continue
                }
                val affectorForgeCardId =
                    effects.firstNotNullOfOrNull { it.affectorForgeCardId }
                        ?: keywordAffectorFallbackForgeCardId
                val affectorId = affectorForgeCardId?.let { keywordAffectorInstanceId?.invoke(it) } ?: InstanceId(0)
                addCreatedKeywordEffectAnnotations(
                    transient,
                    persistent,
                    effects,
                    grpId,
                    affectorId,
                    uniqueAbilityIdAllocator,
                    keywordExtraAbilityGrpIds,
                    // protocol: LayeredEffect.resolving-ability-source
                    resolution?.abilityGrpId?.takeIf {
                        effects.all { resolution.created(it.cardInstanceId, it.fingerprint.staticId) }
                    },
                )
            }
        }

        for (effect in keywordDiff.destroyed) {
            if (effect.abilityGrpId == null) continue
            transient.add(AnnotationBuilder.layeredEffectDestroyed(EffectId(effect.syntheticId)))
            if (effect.counterType != 0) {
                persistent.add(AnnotationBuilder.keywordCounterRevoke(InstanceId(effect.cardInstanceId), effect.counterType))
            }
        }
    }

    private fun addCreatedKeywordEffectAnnotations(
        transient: MutableList<AnnotationInfo>,
        persistent: MutableList<AnnotationInfo>,
        effects: List<EffectTracker.TrackedKeywordEffect>,
        grpId: GrpId,
        affectorId: InstanceId,
        uniqueAbilityIdAllocator: () -> Int,
        keywordExtraAbilityGrpIds: ((InstanceId, String) -> List<GrpId>)?,
        sourceAbilityGrpId: GrpId?,
    ) {
        val keyword = effects.first().keyword
        val effectsWithExtras =
            effects.map { effect ->
                effect to keywordExtraAbilityGrpIds?.invoke(InstanceId(effect.cardInstanceId), keyword).orEmpty()
            }

        for ((effect, extraGrpIds) in effectsWithExtras) {
            val effectId = EffectId(effect.syntheticId)
            val creatureIid = InstanceId(effect.cardInstanceId)
            val grantedId = effect.abilityGrpId?.let(::GrpId) ?: grpId
            val grpIds = listOf(grantedId) + extraGrpIds
            effect.dynamic?.let {
                persistent.add(AnnotationBuilder.dynamicAbility(creatureIid, grantedId, GrpId(it.baseGrpId), it.cost))
            }
            transient.add(
                AnnotationBuilder.layeredEffectCreated(
                    effectId,
                    if (affectorId.value != 0) affectorId else null,
                ),
            )
            persistent.add(
                AnnotationBuilder.addAbilityPacked(
                    affectedId = creatureIid,
                    grpIds = grpIds,
                    effectId = effectId,
                    // protocol: AddAbility.unique-ability-slot
                    uniqueAbilityIds = listOf(effect.uniqueAbilityId) + extraGrpIds.map { uniqueAbilityIdAllocator() },
                    originalAbilityObjectZcids = grpIds.map { affectorId.value },
                    affectorId = affectorId,
                    sourceAbilityGrpId = sourceAbilityGrpId,
                ),
            )
            log.debug(
                "effectAnnotations: keyword grant {} grpIds={} effectId={} iid={}",
                keyword,
                grpIds.map { it.value },
                effectId.value,
                creatureIid.value,
            )
        }
    }
}

/** A controller change at the end of the last temporary layer can reveal an earlier source's expiry. */
private fun LegacyControlLayer.endsWithTemporaryLayer(
    change: GameEvent.ControllerChanged,
    released: Set<ForgeCardId>,
): Boolean = observation == null && change.cardId in released && change.newControllerSeatId != controller

/** A control change can precede its resolving ability's event within the same frame. */
private fun legacyControlResolution(
    events: List<GameEvent>,
    change: GameEvent.ControllerChanged,
): GameEvent.SpellResolved? {
    val index = events.indexOf(change)
    val prior = events.subList(0, index).filterIsInstance<GameEvent.SpellResolved>().lastOrNull()
    return prior ?: events.subList(index + 1, events.size).filterIsInstance<GameEvent.SpellResolved>().firstOrNull { it.abilityGrpId != 0 }
}

/**
 * A keyword counter's grant: the effect starts without an affector and its ability slot rides on the
 * counter's own row, which [leyline.game.state.PersistentAnnotationStore] completes.
 */
private fun addKeywordCounterGrants(
    transient: MutableList<AnnotationInfo>,
    persistent: MutableList<AnnotationInfo>,
    effects: List<EffectTracker.TrackedKeywordEffect>,
    grpId: GrpId,
) {
    for (effect in effects) {
        transient.add(AnnotationBuilder.layeredEffectCreated(EffectId(effect.syntheticId), null))
        // protocol: Counter.keyword-grant
        persistent.add(
            AnnotationBuilder.keywordCounterGrant(
                InstanceId(effect.cardInstanceId),
                effect.counterType,
                grpId,
                effect.uniqueAbilityId,
            ),
        )
    }
}

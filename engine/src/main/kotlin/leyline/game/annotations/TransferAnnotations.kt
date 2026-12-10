package leyline.game.annotations

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.bridge.types.WubrgColorMapping
import leyline.game.data.KeywordAbilityIds
import leyline.game.event.GameEvent
import leyline.game.mapping.FrameIdResolver
import leyline.game.mapping.ZoneIds
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/**
 * Stage 2 of the annotation pipeline: generate annotations for zone transfers.
 *
 * Pure function — no bridge access, no side effects. Independently testable.
 */
object TransferAnnotations {
    /**
     * ManaPaid.id base value. Protocol uses sequential mana payment IDs
     * across the GSM. CastSpell payments typically start at id=3 (after prior
     * persistent annotation IDs 1-2). Best-effort approximation — a proper fix
     * would track a global counter across the GSM.
     */
    private const val MANA_ID_BASE = 3

    data class ConvokePaymentRecord(
        val paymentForgeCardId: ForgeCardId,
        val color: Int,
        val substitutionGrpId: Int = KeywordAbilityIds.CONVOKE,
        val paymentAbilityGrpId: Int = KeywordAbilityIds.CONVOKE_PAYMENT,
    )

    /**
     * Generate annotations for a single zone transfer.
     * **Pure function** — no bridge access, no side effects. Independently testable.
     *
     * Returns (transient annotations, persistent annotations).
     */
    fun annotationsForTransfer(
        transfer: AppliedTransfer,
        actingSeat: SeatId,
        returnRevealInstanceId: InstanceId? = null,
    ): Pair<List<AnnotationInfo>, List<AnnotationInfo>> {
        val origId = InstanceId(transfer.origId)
        val newId = InstanceId(transfer.newId)
        val category = transfer.category
        val srcZone = transfer.srcZoneId
        val destZone = transfer.destZoneId
        val grpId = GrpId(transfer.grpId)
        val affectorId = if (transfer.affectorId != 0) InstanceId(transfer.affectorId) else null
        val altCostGrpId = GrpId(transfer.altCostAbilityGrpId)
        val castAbilityGrpId = GrpId(transfer.castAbilityGrpId)
        val annotations = mutableListOf<AnnotationInfo>()
        val persistent = mutableListOf<AnnotationInfo>()

        if (transfer.openingHandAbilityInstanceId != 0) {
            val abilityId = InstanceId(transfer.openingHandAbilityInstanceId)
            val abilityGrpId = GrpId(transfer.openingHandAbilityGrpId)
            annotations.add(AnnotationBuilder.abilityInstanceCreated(abilityId, origId, srcZone))
            annotations.add(AnnotationBuilder.resolutionStart(abilityId, abilityGrpId))
            if (origId != newId) annotations.add(AnnotationBuilder.objectIdChanged(origId, newId, abilityId))
            annotations.add(AnnotationBuilder.zoneTransfer(newId, srcZone, destZone, category.label, affectorId = abilityId))
            annotations.add(AnnotationBuilder.resolutionComplete(abilityId, abilityGrpId))
            annotations.add(AnnotationBuilder.abilityInstanceDeleted(abilityId, origId))
            annotations.add(
                AnnotationBuilder.userActionTaken(
                    abilityId,
                    SeatId(transfer.openingHandSeatId),
                    ActionType.OpeningHandAction,
                    abilityGrpId,
                ),
            )
        } else {
            when (category) {
                TransferCategory.PlayLand -> {
                    annotations.add(AnnotationBuilder.objectIdChanged(origId, newId))
                    annotations.add(AnnotationBuilder.zoneTransfer(newId, srcZone, destZone, category.label))
                    val actionType = if (transfer.isMdfcLandPlay) ActionType.PlayMdfc else ActionType.Play_add3
                    annotations.add(AnnotationBuilder.userActionTaken(newId, actingSeat, actionType = actionType))
                }
                TransferCategory.CastSpell -> {
                    // Cast-time content split: OIC + ZT ride the announcement frame
                    // (which is the targeting prompt frame for targeted spells, or the
                    // full cast frame for untargeted ones). The mana-payment block and
                    // the cast-action UAT are emitted from the GameEvent.SpellCast
                    // handler in MechanicAnnotations — that handler runs on whichever
                    // drain Forge produces the populated SpellCast event in (same drain
                    // as the zone-change for untargeted spells; the post-target-submit
                    // drain for targeted spells, when Forge has actually paid mana).
                    if (origId != newId) annotations.add(AnnotationBuilder.objectIdChanged(origId, newId, affectorId))
                    annotations.add(AnnotationBuilder.zoneTransfer(newId, srcZone, destZone, category.label, affectorId = affectorId))
                }
                TransferCategory.Resolve -> {
                    val resolvingId = if (origId != newId) origId else newId
                    annotations.add(AnnotationBuilder.resolutionStart(resolvingId, grpId))
                    annotations.add(AnnotationBuilder.resolutionComplete(resolvingId, grpId))
                    if (origId != newId) {
                        annotations.add(AnnotationBuilder.objectIdChanged(origId, newId))
                    }
                    annotations.add(AnnotationBuilder.zoneTransfer(newId, srcZone, destZone, category.label, actingSeat))
                }
                TransferCategory.Sacrifice -> {
                    if (transfer.manaPayments.isNotEmpty()) {
                        emitManaSacrificeBracket(annotations, transfer, actingSeat)
                    } else {
                        if (origId != newId) annotations.add(AnnotationBuilder.objectIdChanged(origId, newId, affectorId))
                        annotations.add(
                            AnnotationBuilder.zoneTransfer(newId, srcZone, destZone, category.label, affectorId = affectorId),
                        )
                    }
                }
                TransferCategory.Destroy, TransferCategory.Countered,
                TransferCategory.Bounce, TransferCategory.Draw, TransferCategory.Discard,
                TransferCategory.Mill, TransferCategory.Surveil, TransferCategory.Exile,
                TransferCategory.Foretell, TransferCategory.Warp,
                TransferCategory.Return, TransferCategory.Search, TransferCategory.Put,
                TransferCategory.SbaDamage, TransferCategory.SbaDeathtouch,
                TransferCategory.SbaLegendRule, TransferCategory.SbaUnattachedAura,
                TransferCategory.ZoneTransfer,
                -> {
                    if (origId != newId) {
                        annotations.add(AnnotationBuilder.objectIdChanged(origId, newId, affectorId))
                    }
                    if (category == TransferCategory.Return &&
                        srcZone == ZoneIds.BATTLEFIELD &&
                        destZone in setOf(ZoneIds.P1_HAND, ZoneIds.P2_HAND)
                    ) {
                        returnRevealInstanceId?.let { revealId ->
                            annotations.add(returnedCardReveal(revealId))
                        }
                    }
                    annotations.add(
                        AnnotationBuilder.zoneTransfer(newId, srcZone, destZone, category.label, affectorId = affectorId),
                    )
                }
            }
        }

        // Persistent: EnteredZoneThisTurn for cards landing in any zone.
        if (destZone != 0) {
            persistent.add(AnnotationBuilder.enteredZoneThisTurn(destZone, newId))
        }

        // Persistent: CastingTimeOption variants (alt-cost / kicker / chooseX)
        // for the just-cast spell. Attached to the staged stack object;
        // deleted via diffDeletedPersistentAnnotationIds when the spell
        // leaves the stack. PersistentAnnotationKind owns the resolver that
        // closes that lifecycle.
        emitCastingTimeOptions(persistent, transfer, category, newId, altCostGrpId, castAbilityGrpId)

        // Persistent: ColorProduction for lands entering the battlefield
        if (category == TransferCategory.PlayLand && transfer.colorOrdinals.isNotEmpty()) {
            persistent.add(AnnotationBuilder.colorProduction(newId, transfer.colorOrdinals))
        }

        return annotations to persistent
    }

    private fun returnedCardReveal(revealId: InstanceId): AnnotationInfo =
        AnnotationBuilder
            .revealedCardCreated(revealId)
            .toBuilder()
            .setAffectorId(revealId.value)
            .build()

    /**
     * Emit the full mana-ability annotation bracket for a sacrifice-for-mana transfer.
     * Matches expected client-facing sequence: AbilityInstanceCreated → TappedUntapped →
     * ObjectIdChanged → ZoneTransfer(Sacrifice) → UserActionTaken(ActivateMana) → ManaPaid →
     * AbilityInstanceDeleted.
     *
     * Note: the tap-for-mana prelude runs first for every payment, then the ZT pair,
     * then the mana-consumed postlude per payment — the OIC+ZT is sandwiched between
     * the two halves (vs the CastSpell path, where OIC+ZT comes before the whole block).
     *
     * **Assumption:** the sacrificed object IS the mana source — we pass `origId` as
     * both the tap target and ManaPaid's `landInstanceId`, ignoring `mp.landInstanceId`.
     * Holds for Treasure / Clue / Blood tokens (self-sacrificing mana sources). Breaks
     * for effects where a non-source permanent is sacrificed as a cost and a *different*
     * permanent produces mana (e.g. Phyrexian Tower). No such call site exists today; if
     * one appears, use `InstanceId(mp.landInstanceId)` here.
     */

    /** Emit CastingTimeOption rows on a CastSpell transfer per the cast mode
     *  signals carried on [AppliedTransfer]. No-op for non-CastSpell transfers
     *  and for casts without any of the mode flags set. */
    private fun emitCastingTimeOptions(
        persistent: MutableList<AnnotationInfo>,
        transfer: AppliedTransfer,
        category: TransferCategory,
        newId: InstanceId,
        altCostGrpId: GrpId,
        castAbilityGrpId: GrpId,
    ) {
        if (category != TransferCategory.CastSpell) return
        if (altCostGrpId.value != 0 || castAbilityGrpId.value != 0) {
            persistent.add(
                AnnotationBuilder.castingTimeOption(
                    stackInstanceId = newId,
                    type = CastingTimeOptionType.CastThroughAbility,
                    alternateCostGrpId = altCostGrpId,
                    castAbilityGrpId = castAbilityGrpId,
                ),
            )
        }
        if (transfer.kickerAbilityGrpId != 0) {
            persistent.add(
                AnnotationBuilder.castingTimeOptionKicker(
                    stackInstanceId = newId,
                    kickerAbilityGrpId = GrpId(transfer.kickerAbilityGrpId),
                ),
            )
        }
        if (transfer.additionalCostGrpId != 0) {
            persistent.add(
                AnnotationBuilder.castingTimeOptionAdditionalCost(
                    stackInstanceId = newId,
                    additionalCostGrpId = GrpId(transfer.additionalCostGrpId),
                ),
            )
        }
        if (transfer.selectedCost != null) {
            persistent.add(
                AnnotationBuilder.castingTimeOptionChosenCost(
                    stackInstanceId = newId,
                    selectedCost = transfer.selectedCost,
                ),
            )
        }
        if (transfer.chosenX != 0) {
            persistent.add(
                AnnotationBuilder.castingTimeOptionChooseX(
                    stackInstanceId = newId,
                    value = transfer.chosenX,
                ),
            )
        }
    }

    private fun emitManaSacrificeBracket(
        annotations: MutableList<AnnotationInfo>,
        transfer: AppliedTransfer,
        actingSeat: SeatId,
    ) {
        val origId = InstanceId(transfer.origId)
        val newId = InstanceId(transfer.newId)
        for (mp in transfer.manaPayments) {
            emitManaTap(annotations, InstanceId(mp.manaAbilityInstanceId), origId, transfer.srcZoneId, mp.tapsSource)
        }
        if (origId != newId) annotations.add(AnnotationBuilder.objectIdChanged(origId, newId))
        annotations.add(
            AnnotationBuilder.zoneTransfer(newId, transfer.srcZoneId, transfer.destZoneId, transfer.category.label),
        )
        for ((i, mp) in transfer.manaPayments.withIndex()) {
            emitManaConsume(annotations, i, mp, spellIid = InstanceId(mp.spellInstanceId), landIid = origId, actingSeat = actingSeat)
        }
    }

    /**
     * Tap-for-mana prelude: (AbilityInstanceCreated, TappedUntapped) for one land.
     * Used by both the CastSpell path and the Sacrifice path. A mana ability without
     * a {T} cost leaves its source untapped, so [tapsSource] false omits TappedUntapped.
     */
    private fun emitManaTap(
        annotations: MutableList<AnnotationInfo>,
        manaAbilityIid: InstanceId,
        landIid: InstanceId,
        sourceZoneId: Int,
        tapsSource: Boolean,
    ) {
        annotations.add(
            AnnotationBuilder.abilityInstanceCreated(
                abilityInstanceId = manaAbilityIid,
                affectorId = landIid,
                sourceZoneId = sourceZoneId,
            ),
        )
        if (tapsSource) {
            annotations.add(
                AnnotationBuilder.tappedUntappedPermanent(permanentId = landIid, abilityId = manaAbilityIid),
            )
        }
    }

    /**
     * Mana-consumed postlude: (UserActionTaken, ManaPaid, AbilityInstanceDeleted) for
     * one land's contribution to a spell or ability. [spellIid] is the consumer of
     * the mana, [landIid] is the producer.
     */
    private fun emitManaConsume(
        annotations: MutableList<AnnotationInfo>,
        index: Int,
        mp: ManaPaymentRecord,
        spellIid: InstanceId,
        landIid: InstanceId,
        actingSeat: SeatId,
    ) {
        val manaAbilityIid = InstanceId(mp.manaAbilityInstanceId)
        annotations.add(
            AnnotationBuilder.userActionTaken(
                instanceId = manaAbilityIid,
                seatId = actingSeat,
                actionType = ActionType.ActivateMana,
                abilityGrpId = GrpId(mp.abilityGrpId),
            ),
        )
        annotations.add(
            AnnotationBuilder.manaPaid(
                spellInstanceId = spellIid,
                landInstanceId = landIid,
                manaId = index + MANA_ID_BASE,
                color = WubrgColorMapping.manaColorNumberForPaidMana(mp.color),
            ),
        )
        annotations.add(AnnotationBuilder.abilityInstanceDeleted(manaAbilityIid, landIid))
    }

    /**
     * Cast-event annotations: one mana-ability bracket per mana source plus the cast-action UAT.
     * A bracket is AbilityInstanceCreated, TappedUntappedPermanent (only when a payment
     * taps the source), one UserActionTaken per distinct mana ability of the source,
     * one ManaPaid per mana the source paid, then AbilityInstanceDeleted. A source whose mana
     * was all floated earlier ([GameEvent.ManaPayment.fromPool]) adds only its ManaPaid rows.
     *
     * Driven by [GameEvent.SpellCast] rather than [AppliedTransfer] so the bracket
     * lands on whichever drain Forge produces the populated event in:
     *
     * - Untargeted cast: SpellCast and the Hand→Stack ZoneChanged arrive in the
     *   same drain, so OIC + ZT (from [annotationsForTransfer]) and this bracket
     *   share one GSM.
     * - Targeted cast: SpellCast fires only after target submission and cost
     *   payment, so this bracket lands on the post-submit GSM
     *   (TARGETS_CONFIRMED), separate from the announce GSM (CAST_TARGETED)
     *   which carries only OIC + ZT + persistent.
     *
     * Triggered Ability gameObjects are skipped — they ride separate paths.
     * Player-activated Ability gameObjects use the same per-source mana
     * brackets, then emit an Activate UserActionTaken keyed on the stack ability.
     */
    private fun manaPaymentAnnotations(
        payments: List<GameEvent.ManaPayment>,
        seatId: SeatId,
        spellIid: InstanceId,
        idResolver: (ForgeCardId) -> InstanceId,
        manaAbilityGrpIdResolver: (ForgeCardId) -> GrpId,
    ): List<AnnotationInfo> {
        val annotations = mutableListOf<AnnotationInfo>()
        // One bracket per source: an activation that makes several mana (Sol Ring, Phyrexian Tower)
        // is created, tapped and deleted once, with one ManaPaid per mana inside it.
        val bySource = payments.withIndex().groupBy { it.value.sourceCardId }
        for ((sourceCardId, sourcePayments) in bySource) {
            val landIid = idResolver(sourceCardId)
            // Floated mana: its activation was published when it was made, so only ManaPaid remains.
            val activatedNow = !sourcePayments.all { it.value.fromPool }
            val manaAbilityIid = idResolver(FrameIdResolver.manaAbilityForgeId(sourceCardId))
            if (activatedNow) {
                emitManaTap(annotations, manaAbilityIid, landIid, ZoneIds.BATTLEFIELD, sourcePayments.any { it.value.tapsSource })
                // A source paying through more than one of its mana abilities names each of them.
                sourcePayments
                    .map { MechanicSourceProjection.paymentAbilityGrpId(it.value, manaAbilityGrpIdResolver) }
                    .distinct()
                    .forEach { abilityGrpId ->
                        annotations.add(
                            AnnotationBuilder.userActionTaken(
                                instanceId = manaAbilityIid,
                                seatId = seatId,
                                actionType = ActionType.ActivateMana,
                                abilityGrpId = abilityGrpId,
                            ),
                        )
                    }
            }
            for ((i, mp) in sourcePayments) {
                annotations.add(
                    AnnotationBuilder.manaPaid(
                        spellInstanceId = spellIid,
                        landInstanceId = landIid,
                        manaId = i + MANA_ID_BASE,
                        color = WubrgColorMapping.manaColorNumberForPaidMana(mp.color),
                    ),
                )
            }
            if (activatedNow) annotations.add(AnnotationBuilder.abilityInstanceDeleted(manaAbilityIid, landIid))
        }
        return annotations
    }

    /**
     * The bracket for an activation that floats its mana: AbilityInstanceCreated, the tap when
     * [tapsSource], UserActionTaken and AbilityInstanceDeleted. The spell that later spends the
     * mana adds only its ManaPaid rows ([GameEvent.ManaPayment.fromPool]).
     */
    internal fun floatedManaAnnotations(
        ev: GameEvent.ManaAbilityActivated,
        tapsSource: Boolean,
        idResolver: (ForgeCardId) -> InstanceId,
        manaAbilityGrpIdResolver: (ForgeCardId) -> GrpId,
    ): List<AnnotationInfo> {
        val annotations = mutableListOf<AnnotationInfo>()
        val sourceIid = idResolver(ev.cardId)
        val manaAbilityIid = idResolver(FrameIdResolver.manaAbilityForgeId(ev.cardId))
        emitManaTap(annotations, manaAbilityIid, sourceIid, ZoneIds.BATTLEFIELD, tapsSource)
        annotations.add(
            AnnotationBuilder.userActionTaken(
                instanceId = manaAbilityIid,
                seatId = ev.seatId,
                actionType = ActionType.ActivateMana,
                abilityGrpId = ev.abilityGrpId.takeIf { it != 0 }?.let(::GrpId) ?: manaAbilityGrpIdResolver(ev.cardId),
            ),
        )
        annotations.add(AnnotationBuilder.abilityInstanceDeleted(manaAbilityIid, sourceIid))
        return annotations
    }

    internal fun companionPaymentAnnotations(
        event: GameEvent.CompanionToHand,
        idResolver: (ForgeCardId) -> InstanceId,
        manaAbilityGrpIdResolver: (ForgeCardId) -> GrpId,
    ): List<AnnotationInfo> =
        manaPaymentAnnotations(event.manaPayments, event.seatId, InstanceId(event.originalInstanceId), idResolver, manaAbilityGrpIdResolver)

    internal fun castSpellEventAnnotations(
        ev: GameEvent.SpellCast,
        idResolver: (ForgeCardId) -> InstanceId,
        manaAbilityGrpIdResolver: (ForgeCardId) -> GrpId,
        stackInstanceResolver: (GameEvent.SpellCast) -> InstanceId? = { null },
        convokePayments: List<ConvokePaymentRecord> = emptyList(),
    ): List<AnnotationInfo> {
        if (ev.isAbility && !ev.isTrigger) {
            return activatedAbilityEventAnnotations(ev, idResolver, manaAbilityGrpIdResolver, stackInstanceResolver)
        }
        if (ev.isAbility) return emptyList()
        val annotations = mutableListOf<AnnotationInfo>()
        val spellIid = stackInstanceResolver(ev) ?: ev.stackInstanceId.takeIf { it != 0 }?.let(::InstanceId) ?: idResolver(ev.cardId)
        for (sourceIid in ev.delvePaymentInstanceIds) {
            annotations.add(
                AnnotationBuilder.manaPaid(
                    spellInstanceId = spellIid,
                    landInstanceId = sourceIid,
                    manaId = null,
                    color = ManaColor.Generic.number,
                    substitutionGrpId = GrpId(KeywordAbilityIds.DELVE),
                ),
            )
        }
        annotations.addAll(manaPaymentAnnotations(ev.manaPayments, ev.seatId, spellIid, idResolver, manaAbilityGrpIdResolver))
        for (payment in convokePayments) {
            emitConvokePayment(
                annotations = annotations,
                payment = payment,
                spellIid = spellIid,
                actingSeat = ev.seatId,
                idResolver = idResolver,
            )
        }
        val castActionType =
            when {
                ev.isMdfc -> ActionType.CastMdfc
                ev.isOmen -> ActionType.CastOmen
                ev.isAdventure -> ActionType.CastAdventure
                else -> ActionType.Cast
            }
        val altCostGrpId = GrpId(ev.altCostAbilityGrpId)
        val castAbilityGrpId = GrpId(ev.castAbilityGrpId)
        val actionAbilityGrpId =
            castAbilityGrpId.takeUnless { altCostGrpId.value != 0 && it == altCostGrpId } ?: GrpId(0)
        annotations.add(
            AnnotationBuilder.userActionTaken(
                instanceId = spellIid,
                seatId = ev.seatId,
                actionType = castActionType,
                abilityGrpId = actionAbilityGrpId,
                alternativeGrpId = altCostGrpId,
            ),
        )
        return annotations
    }

    private fun activatedAbilityEventAnnotations(
        ev: GameEvent.SpellCast,
        idResolver: (ForgeCardId) -> InstanceId,
        manaAbilityGrpIdResolver: (ForgeCardId) -> GrpId,
        stackInstanceResolver: (GameEvent.SpellCast) -> InstanceId? = { null },
    ): List<AnnotationInfo> {
        val abilityIid = stackInstanceResolver(ev) ?: ev.stackInstanceId.takeIf { it != 0 }?.let(::InstanceId) ?: idResolver(ev.cardId)
        val annotations =
            manaPaymentAnnotations(
                ev.manaPayments,
                ev.seatId,
                abilityIid,
                idResolver,
                manaAbilityGrpIdResolver,
            ).toMutableList()
        annotations.add(
            AnnotationBuilder.userActionTaken(
                instanceId = abilityIid,
                seatId = ev.seatId,
                actionType = ActionType.Activate_add3,
                abilityGrpId = GrpId(ev.activationActionGrpId.takeIf { it != 0 } ?: ev.abilityGrpId),
            ),
        )
        return annotations
    }

    private fun emitConvokePayment(
        annotations: MutableList<AnnotationInfo>,
        payment: ConvokePaymentRecord,
        spellIid: InstanceId,
        actingSeat: SeatId,
        idResolver: (ForgeCardId) -> InstanceId,
    ) {
        val paymentSourceIid = idResolver(payment.paymentForgeCardId)
        val paymentAbilityIid = idResolver(FrameIdResolver.costPaymentAbilityForgeId(payment.paymentForgeCardId))
        annotations.add(
            AnnotationBuilder.abilityInstanceCreated(
                abilityInstanceId = paymentAbilityIid,
                affectorId = paymentSourceIid,
                sourceZoneId = ZoneIds.BATTLEFIELD,
            ),
        )
        annotations.add(AnnotationBuilder.tappedUntappedPermanent(paymentSourceIid, paymentAbilityIid))
        annotations.add(AnnotationBuilder.resolutionStart(paymentAbilityIid, GrpId(payment.paymentAbilityGrpId)))
        annotations.add(
            AnnotationBuilder.manaPaid(
                spellInstanceId = spellIid,
                landInstanceId = paymentSourceIid,
                manaId = null,
                color = payment.color,
                substitutionGrpId = GrpId(payment.substitutionGrpId),
            ),
        )
        annotations.add(AnnotationBuilder.abilityInstanceDeleted(paymentAbilityIid, paymentSourceIid))
        annotations.add(
            AnnotationBuilder.userActionTaken(
                instanceId = paymentAbilityIid,
                seatId = actingSeat,
                actionType = ActionType.MakePayment,
                abilityGrpId = GrpId(payment.paymentAbilityGrpId),
            ),
        )
    }

    internal fun castSpellEventPersistentAnnotations(
        ev: GameEvent.SpellCast,
        idResolver: (ForgeCardId) -> InstanceId,
        stackInstanceResolver: (GameEvent.SpellCast) -> InstanceId? = { null },
    ): List<AnnotationInfo> {
        if (ev.isAbility) return emptyList()
        val spellIid = stackInstanceResolver(ev) ?: ev.stackInstanceId.takeIf { it != 0 }?.let(::InstanceId) ?: idResolver(ev.cardId)
        val annotations = mutableListOf<AnnotationInfo>()
        if (ev.altCostAbilityGrpId != 0 || ev.castAbilityGrpId != 0) {
            val altCostGrpId = GrpId(ev.altCostAbilityGrpId)
            annotations.add(
                AnnotationBuilder.castingTimeOption(
                    stackInstanceId = spellIid,
                    type = CastingTimeOptionType.CastThroughAbility,
                    alternateCostGrpId = altCostGrpId,
                    castAbilityGrpId = GrpId(ev.castAbilityGrpId),
                ),
            )
        }
        if (ev.kickerAbilityGrpId != 0) {
            annotations.add(
                AnnotationBuilder.castingTimeOptionKicker(
                    stackInstanceId = spellIid,
                    kickerAbilityGrpId = GrpId(ev.kickerAbilityGrpId),
                ),
            )
        }
        if (ev.additionalCostGrpId != 0) {
            annotations.add(
                AnnotationBuilder.castingTimeOptionAdditionalCost(
                    stackInstanceId = spellIid,
                    additionalCostGrpId = GrpId(ev.additionalCostGrpId),
                ),
            )
        }
        if (ev.selectedCost != null) {
            annotations.add(AnnotationBuilder.castingTimeOptionChosenCost(spellIid, ev.selectedCost))
        }
        if (ev.chosenX != 0) {
            annotations.add(AnnotationBuilder.castingTimeOptionChooseX(spellIid, ev.chosenX))
        }
        return annotations
    }
}

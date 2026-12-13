package leyline.game.mapping

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.bridge.types.StackAbilityKey
import leyline.game.annotations.TransferResult
import leyline.game.snapshot.GsmSnapshot
import leyline.game.snapshot.LinkedFaceRole
import leyline.game.state.ProjectionIdentityWorkspace

/**
 * Frame-local instance-id resolver.
 *
 * Inside one [StateProjectionCompiler] call there are three different ways
 * to answer "what's the instance id of X right now?":
 *
 * - [ProjectionIdentityWorkspace.getOrAlloc] — the caller-supplied projection
 *   workspace holds the tentative iid for any allocation until shell commit.
 * - `transfer.newId` from the active [TransferResult] — the post-realloc iid;
 *   only annotation builders that already loop over `transferResult.transfers`
 *   see this directly.
 * - A [StackAbilityKey] for a stack-resident ability, distinct from the card
 *   and payment-ability keys.
 *
 * The resolver unifies these into one frame-scoped object. Construct after
 * [leyline.game.annotations.ZoneTransferDetector.detectZoneTransfers] returns
 * (when the realloc plan is known); pass into downstream consumers that want
 * "the iid the client will see at the end of this frame".
 *
 * Companion helpers cover the call sites that don't have a resolver instance —
 * `ZoneTransferDetector` itself runs *before* the resolver exists, and only
 * needs the payment and synthetic-object keys.
 *
 * **Threading**: one caller owns the supplied workspace for the resolver's
 * lifetime. The resolver performs no ambient registry or bridge lookup.
 */
class FrameIdResolver(
    private val identities: ProjectionIdentityWorkspace,
    private val postReallocIids: Map<ForgeCardId, InstanceId> = emptyMap(),
) {
    /**
     * Card iid as the client will see it at the end of this frame.
     *
     * For zone-transferred cards in this frame, returns the post-realloc iid
     * planned by `ZoneTransferDetector` (committed with the frame transition).
     * For everything else, falls back to the projection workspace's current
     * iid (the post-realloc iid for un-transferred cards).
     */
    fun cardIid(forgeId: ForgeCardId): InstanceId = postReallocIids[forgeId] ?: identities.getOrAlloc(forgeId)

    /** Instance for a stack ability that Forge identifies by its SpellAbility ID. */
    fun triggerStackAbilityIid(forgeAbilityId: Int): InstanceId = identities.getOrAlloc(StackAbilityKey.FromAbility(forgeAbilityId))

    /** Source-keyed instance for a stack ability whose Forge SpellAbility ID is unavailable. */
    fun stackAbilityIid(sourceForgeId: ForgeCardId): InstanceId = identities.getOrAlloc(StackAbilityKey.FromCard(sourceForgeId))

    /** Iid for a per-payment mana Ability gameObject. */
    fun manaAbilityIid(sourceForgeId: ForgeCardId): InstanceId = identities.getOrAlloc(manaAbilityForgeId(sourceForgeId))

    /** Iid for a non-mana cost-payment Ability gameObject, such as a Convoke reducer click. */
    fun costPaymentAbilityIid(sourceForgeId: ForgeCardId): InstanceId = identities.getOrAlloc(costPaymentAbilityForgeId(sourceForgeId))

    /**
     * Every iid alive on the stack at the end of this frame — both card spells
     * (in `snap.zones[STACK].contents`) and stack-resident Ability gameObjects
     * (synthesised from `snap.stack.entries`). Drives `TriggeringObject`
     * lifecycle expiry: a row sticks while its ability iid is in this set and
     * prunes when it's no longer present.
     */
    fun stackInstanceIds(snap: GsmSnapshot): Set<Int> =
        buildSet {
            val cardIids = mutableSetOf<Int>()
            snap.zones[ZoneIds.STACK]?.contents?.forEach { fid ->
                val iid = cardIid(fid).value
                cardIids += iid
                add(iid)
            }
            for (entry in snap.stack.entries) {
                val cIid = cardIid(entry.forgeCardId).value
                if (cIid in cardIids) continue
                add(identities.getOrAlloc(StackAbilityKey.of(entry.forgeAbilityId, entry.forgeCardId)).value)
            }
        }

    /** All iids on the battlefield at the end of this frame. */
    fun battlefieldInstanceIds(snap: GsmSnapshot): Set<Int> =
        snap.zones[ZoneIds.BATTLEFIELD]
            ?.contents
            ?.map { cardIid(it).value }
            ?.toSet()
            .orEmpty()

    companion object {
        /** Offset added to land forge IDs for per-payment mana Ability gameObjects. */
        private const val MANA_ABILITY_ID_OFFSET = 200_000

        /** Offset added to source card forge IDs for DisturbBack face objects. */
        private const val DISTURB_BACK_ID_OFFSET = 300_000

        /** Offset added to source card forge IDs for non-mana payment Ability gameObjects. */
        private const val COST_PAYMENT_ABILITY_ID_OFFSET = 400_000

        /** Offset added to a delayed-trigger source for its client-side holder object. */
        private const val DELAYED_TRIGGER_HOLDER_ID_OFFSET = 90_000_000

        /** Offset for the player-owned TriggerHolder that carries Start your engines. */
        private const val SPEED_TRIGGER_HOLDER_ID_OFFSET = 100_000_000

        /** Surrogate forge ID for a per-payment mana Ability gameObject. */
        fun manaAbilityForgeId(sourceForgeId: ForgeCardId): ForgeCardId = ForgeCardId(sourceForgeId.value + MANA_ABILITY_ID_OFFSET)

        /** Surrogate forge ID for a non-mana cost-payment Ability gameObject. */
        fun costPaymentAbilityForgeId(sourceForgeId: ForgeCardId): ForgeCardId =
            ForgeCardId(sourceForgeId.value + COST_PAYMENT_ABILITY_ID_OFFSET)

        /** Surrogate forge ID for a DisturbBack face object. */
        fun disturbBackForgeId(sourceForgeId: ForgeCardId): ForgeCardId = ForgeCardId(sourceForgeId.value + DISTURB_BACK_ID_OFFSET)

        /** Surrogate forge ID for the delayed-trigger holder owned by [sourceForgeId]. */
        fun delayedTriggerHolderForgeId(sourceForgeId: ForgeCardId): ForgeCardId =
            ForgeCardId(sourceForgeId.value + DELAYED_TRIGGER_HOLDER_ID_OFFSET)

        /** Surrogate forge ID for a player's persistent speed trigger holder. */
        fun speedTriggerHolderForgeId(seatId: SeatId): ForgeCardId = ForgeCardId(SPEED_TRIGGER_HOLDER_ID_OFFSET + seatId.value)

        /** Iid for a player's persistent speed trigger holder. */
        fun speedTriggerHolderIid(seatId: SeatId): InstanceId = InstanceId(SPEED_TRIGGER_HOLDER_ID_OFFSET + seatId.value)

        /** Surrogate keyed by one parent object lifetime and linked-face role. */
        fun linkedFaceCompanionForgeId(
            parentInstanceId: InstanceId,
            role: LinkedFaceRole,
        ): ForgeCardId = ForgeCardId(parentInstanceId.value + role.companionIdOffset)

        /** Build the post-realloc map a [FrameIdResolver] needs from a [TransferResult]. */
        fun postReallocIids(transferResult: TransferResult): Map<ForgeCardId, InstanceId> =
            transferResult.transfers
                .mapNotNull { transfer ->
                    transfer.forgeCardId?.let { fid -> fid to InstanceId(transfer.newId) }
                }.toMap()
    }
}

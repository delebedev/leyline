package leyline.bridge.handoff

import leyline.bridge.types.ForgeCardId
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.AutoTapSolution
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/** One immutable candidate in a coordinator-owned mana-source payment window. */
data class ManaSourcePaymentCandidateValue(
    val originalOptionIndex: Int,
    val forgeCardId: ForgeCardId,
    val grpId: Int,
    val fromCreature: Boolean,
    val paymentColor: ManaColor,
    val costColors: List<ManaColor>,
)

/** One accepted source payment retained across iterative PayCosts presentations. */
data class ManaSourcePaymentSelectionValue(
    val originalOptionIndex: Int,
    val forgeCardId: ForgeCardId,
    val paymentColor: ManaColor,
    val costColors: List<ManaColor>,
)

/** Immutable materialization input for one iterative mana-source payment presentation. */
data class ManaSourcePaymentWindowValue(
    val kind: ManaSourcePaymentKind,
    val candidates: List<ManaSourcePaymentCandidateValue>,
    val selections: List<ManaSourcePaymentSelectionValue>,
    val manaCost: List<Pair<List<ManaColor>, Int>>,
    val sourceForgeCardId: ForgeCardId?,
    val sourceGrpId: Int,
    val sourceAbilityGrpId: Int,
    val costString: String?,
    val defaultOptionIndex: Int,
    val maxSelection: Int,
    /** [manaCost] before floating mana pays part of it; selections reduce this cost. */
    val costBeforePool: List<Pair<List<ManaColor>, Int>> = manaCost,
    /** The player's other mana sources, offered as `Activate_Mana` beside the candidates. */
    val manaAbilities: List<ManaSourcePaymentManaAbilityValue> = emptyList(),
    /** Forge's plan for paying the rest of the cost with mana; null when its sources cannot, and always for waterbend. */
    val autoTapSolution: AutoTapSolution? = null,
    /**
     * Nothing is left to pay, or Forge can pay the rest with mana, without a {T} ability of the chosen cards:
     * Done completes the payment. It can hold with no [autoTapSolution], as for every waterbend payment.
     */
    val manaPaysRest: Boolean = false,
    /** Forge ID of the stack ability the mana pays for; null when it is asked for the source card. */
    val stackAbilityForgeId: Int? = null,
)

/** A mana ability the player can activate while a mana-source payment window is open. */
data class ManaSourcePaymentManaAbilityValue(
    val forgeCardId: ForgeCardId,
    val action: Action,
)

/** Current client-correlated identity of an iterative mana-source payment window. */
data class PublishedManaSourcePaymentInteraction(
    val interactionId: String,
    val gameStateId: Int,
    val kind: ManaSourcePaymentKind,
    /** See [ManaSourcePaymentWindowValue.manaPaysRest]. */
    val manaPaysRest: Boolean = false,
)

data class ManaSourcePaymentCommandReceipt(
    val interactionId: String,
    val completed: Boolean,
    val deliveryToken: Long? = null,
)

/** Exact engine result, including the shard selected for each original option. */
data class ManaSourcePaymentResult(
    val optionIndices: List<Int>,
    val shards: List<ManaSourcePaymentShardValue>,
    /** The player declined an optional payment, or its window timed out. */
    val declined: Boolean = false,
    /** The player abandoned the spell or ability: nothing is tapped and the cost stays unpaid. */
    val cancelled: Boolean = false,
)

data class ManaSourcePaymentShardValue(
    val originalOptionIndex: Int,
    val costColors: List<ManaColor>,
)

/** Final engine payment truth used to replace any provisional presentation facts. */
data class FinalManaSourcePaymentValue(
    val kind: ManaSourcePaymentKind,
    val sourceForgeCardId: ForgeCardId,
    val payments: List<FinalManaSourcePaymentEntryValue>,
)

data class FinalManaSourcePaymentEntryValue(
    val paymentForgeCardId: ForgeCardId,
    val paymentColor: ManaColor,
)

/** The window timed out; [paid] keeps the payments the player made before it did. */
class ManaSourcePaymentTimeoutException(
    val paid: ManaSourcePaymentResult,
) : RuntimeException("Mana-source payment timed out")

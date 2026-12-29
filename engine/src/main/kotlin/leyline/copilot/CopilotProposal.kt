package leyline.copilot

import kotlinx.serialization.Serializable

/**
 * The Forge-AI decision brain's proposed response for one pending human-seat
 * prompt. The explanatory fields support local diagnostics; [responses] is
 * the deliverable form of the same decision.
 *
 * [intent] is the acceptance verb (`play_land`, `cast`, `cast_mdfc`,
 * `activate`, `target`, `pay_cost`, `select_n`, `modal`, `mana_type`,
 * `optional_cost`, `numeric`, `card_name`, `attack`, `block`, `pass`, `choose_starting_player`,
 * `select_replacement`) or the sentinel `unrealizable` when the AI produced
 * no response the current decoder can map. [responseIds] is the flat list of
 * instance ids (or grpIds/ctoIds)
 * the client would submit — the surface for diffing a client-submitted
 * response against this proposed one.
 *
 * Public because it crosses the module boundary to the dev HTTP surface; the
 * decision vocabulary it is translated from stays engine-internal.
 */
@Serializable
data class CopilotProposal(
    val intent: String,
    val promptType: String,
    val seat: Int,
    /** Stable identity of the prompt this proposal answers. */
    val promptKey: String? = null,
    val gameStateId: Int? = null,
    val respId: Int? = null,
    /** Primary card the decision centres on (play_land / cast / activate). */
    val card: EntityRef? = null,
    /** Activated-ability grpId for `activate`. */
    val abilityGrpId: Int? = null,
    /** Alternative-cost grpId for `cast_mdfc` / other alt casts. */
    val alternativeGrpId: Int? = null,
    /** Selected entities: target / select_n / pay_cost / attack. */
    val targets: List<EntityRef> = emptyList(),
    /** Desired target ids keyed by the GRE target group's targetIdx. */
    val targetGroups: Map<String, List<Int>> = emptyMap(),
    /** Ordered group destinations and their assigned cards for `group`. */
    val groupAssignments: List<GroupAssignment> = emptyList(),
    /** Per-assigner recipient damage carried by `assign_damage`. */
    val combatDamageAssignments: List<CombatDamageAssignment> = emptyList(),
    /** The offered player seat or permanent chosen as each attacker's defender. */
    val attackRecipients: List<AttackRecipient> = emptyList(),
    /** Blocker→attacker assignments for `block`. */
    val blocks: List<BlockAssignment> = emptyList(),
    /** Chosen modal grpIds for `modal`. */
    val modalGrpIds: List<Int> = emptyList(),
    /** Per-cto mana-color picks for `mana_type`. */
    val manaTypes: List<ManaTypeChoice> = emptyList(),
    /** Chosen numeric value for `numeric`. */
    val numericValue: Int? = null,
    /** Chosen card name for `card_name`. */
    val cardName: String? = null,
    /** Fixed-total per-target amounts for `distribute`, or counters per source for `gather_counters`. */
    val distribution: List<DistributionAmount> = emptyList(),
    /** Accept (true) or decline (false) for `optional_action`. */
    val accept: Boolean? = null,
    /** True when an action at priority keeps priority after it (`autoPassPriority=No`). */
    val holdPriority: Boolean? = null,
    /** Casting-time-option id for `optional_cost` and `alternate_cost`; the chosen branch is in [responseIds]. */
    val ctoId: Int? = null,
    /** Request-local replacement-effect id selected for `select_replacement`. */
    val replacementEffectId: Int? = null,
    /** Flat ids the client should submit — the client-vs-proposal diff surface. */
    val responseIds: List<Int> = emptyList(),
    /** Serialized response messages, in delivery order. Empty when no response can be built. */
    val responses: List<String> = emptyList(),
    /**
     * Why the AI response could not be mapped, for `unrealizable`. On a deliverable proposal,
     * why its answer is weaker than a considered one: a blind or an unconsidered answer.
     */
    val reason: String? = null,
    /** Policy that chose the desired decision, when known. Supplied decisions have no policy. */
    val decisionSource: String? = null,
    /**
     * Desired attacker to defender or blocker to attacker pairs, distinct from the next response.
     * Null means unavailable, an empty map means none. A null defender is the implicit duel opponent.
     * A player may already have declared other creatures that the next response leaves in place.
     */
    val combatPlan: Map<Int, Int?>? = null,
)

/** A resolved game entity (card or player) the client can locate a UI handle for. */
@Serializable
data class EntityRef(
    val instanceId: Int,
    /** `card` or `player`. */
    val kind: String = "card",
    val name: String? = null,
    val grpId: Int? = null,
    val zone: String? = null,
    val ownerSeat: Int? = null,
)

@Serializable
data class AttackRecipient(
    val attackerId: Int,
    val recipientId: Int,
)

@Serializable
data class BlockAssignment(
    val blocker: EntityRef,
    val attacker: EntityRef,
)

@Serializable
data class GroupAssignment(
    val zoneType: Int,
    val subZoneType: Int,
    val instanceIds: List<Int>,
)

@Serializable
data class CombatDamageAssignment(
    val assignerId: Int,
    val recipients: List<CombatDamageRecipient>,
)

@Serializable
data class CombatDamageRecipient(
    val recipientId: Int,
    val amount: Int,
)

@Serializable
data class ManaTypeChoice(
    val ctoId: Int,
    val color: String,
)

@Serializable
data class DistributionAmount(
    val instanceId: Int,
    val amount: Int,
)

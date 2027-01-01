package leyline.copilot

import kotlinx.serialization.Serializable
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.DamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.DeclareAttackersReq
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/**
 * A decision chosen by the caller for a seat's pending prompt, written in the
 * [CopilotProposal] vocabulary. [CopilotProposalService.realize] maps it onto
 * the decision type [CopilotProposalRealizer] already encodes, so a supplied
 * decision and the equivalent Forge-AI decision produce the same responses.
 *
 * [intent] takes the proposal's verbs. Every id is a bare instance id
 * unless named otherwise, where the proposal reports an `EntityRef`; fields
 * outside this class are rejected. `auto_tap` reads the solution index from
 * [ctoId], as the proposal reports it. `attack` names attackers in [targets]
 * and can specify their offered player or permanent in [attackRecipients].
 */
@Serializable
data class SuppliedDecision(
    val intent: String,
    /** Instance id of the acting card for play_land / cast / activate / perform. */
    val card: Int? = null,
    val abilityGrpId: Int? = null,
    val alternativeGrpId: Int? = null,
    /** Selected ids for target (one target group), attack, select_n, pay_cost, search, order; the branch for alternate_cost. */
    val targets: List<Int> = emptyList(),
    /** Desired target ids keyed by the target group's targetIdx. */
    val targetGroups: Map<String, List<Int>> = emptyMap(),
    val blocks: List<SuppliedBlock> = emptyList(),
    val modalGrpIds: List<Int> = emptyList(),
    val manaTypes: List<ManaTypeChoice> = emptyList(),
    val numericValue: Int? = null,
    val distribution: List<DistributionAmount> = emptyList(),
    val accept: Boolean? = null,
    val ctoId: Int? = null,
    val replacementEffectId: Int? = null,
    /** For an action offered at priority: true keeps priority after it, as `autoPassPriority=No`. */
    val holdPriority: Boolean? = null,
    val attackRecipients: List<AttackRecipient> = emptyList(),
)

@Serializable
data class SuppliedBlock(
    val blocker: Int,
    val attacker: Int,
)

internal sealed interface SuppliedMapping {
    data class Decision(
        val decision: SimDecision,
    ) : SuppliedMapping

    data object StartingPlayer : SuppliedMapping

    data class Inexpressible(
        val reason: String,
    ) : SuppliedMapping
}

/**
 * Maps a [SuppliedDecision] onto [SimDecision] against the prompt it answers.
 * Actions are taken verbatim from the prompt's offers and replacement rows
 * from the prompt's rows; nothing is encoded here.
 */
internal object SuppliedDecisionMapper {
    private val actionIntents = setOf("play_land", "cast", "cast_mdfc", "cast_adventure", "cast_omen", "activate", "perform")

    /** Intents a proposal can report that the supplied vocabulary cannot express, with what is missing. */
    private val inexpressibleIntents =
        mapOf(
            "group" to "the cards placed in each group",
            "assign_damage" to "per-recipient damage assignments with their bounds",
            "card_name" to "a card name",
            "mulligan" to "a mulligan decision other than keep_hand",
            "gather_counters" to "how many counters each source gives up",
            "select_counters" to "the counter type and count chosen per object",
        )

    /** Prompt types each intent answers. `cancel` answers several prompts and is not listed. */
    private val promptFor: Map<String, Set<GREMessageType>> =
        buildMap {
            actionIntents.forEach { put(it, setOf(GREMessageType.ActionsAvailableReq_695e)) }
            put("perform", setOf(GREMessageType.ActionsAvailableReq_695e, GREMessageType.PayCostsReq_695e))
            put("pass", setOf(GREMessageType.ActionsAvailableReq_695e, GREMessageType.PayCostsReq_695e))
            put("keep_hand", setOf(GREMessageType.MulliganReq_aa0d))
            put("choose_starting_player", setOf(GREMessageType.ChooseStartingPlayerReq_695e))
            put("target", setOf(GREMessageType.SelectTargetsReq_695e))
            put("submit_targets", setOf(GREMessageType.SelectTargetsReq_695e))
            put("attack", setOf(GREMessageType.DeclareAttackersReq_695e))
            put("submit_attackers", setOf(GREMessageType.DeclareAttackersReq_695e))
            put("block", setOf(GREMessageType.DeclareBlockersReq_695e))
            put("submit_blockers", setOf(GREMessageType.DeclareBlockersReq_695e))
            put("select_n", setOf(GREMessageType.SelectNreq))
            put("pay_cost", setOf(GREMessageType.PayCostsReq_695e))
            put("auto_tap", setOf(GREMessageType.PayCostsReq_695e))
            put("order", setOf(GREMessageType.OrderReq_695e))
            put("search", setOf(GREMessageType.SearchReq_695e, GREMessageType.SearchFromGroupsReq_695e))
            put("modal", setOf(GREMessageType.CastingTimeOptionsReq_695e))
            put("mana_type", setOf(GREMessageType.CastingTimeOptionsReq_695e))
            put("optional_cost", setOf(GREMessageType.CastingTimeOptionsReq_695e))
            put("alternate_cost", setOf(GREMessageType.CastingTimeOptionsReq_695e))
            put("numeric", setOf(GREMessageType.NumericInputReq_695e, GREMessageType.CastingTimeOptionsReq_695e))
            put("optional_action", setOf(GREMessageType.OptionalActionMessage_695e))
            put("distribute", setOf(GREMessageType.DistributionReq_695e))
            put("select_replacement", setOf(GREMessageType.SelectReplacementReq_695e))
        }

    @Suppress("CyclomaticComplexMethod")
    fun map(
        supplied: SuppliedDecision,
        prompt: GREToClientMessage,
    ): SuppliedMapping {
        val intent = supplied.intent
        inexpressibleIntents[intent]?.let { return inexpressible("$intent needs $it, which the decision vocabulary does not carry") }
        promptFor[intent]?.let { expected ->
            if (prompt.type !in expected) return inexpressible("$intent answers ${expected.joinToString(" or ")}, not ${prompt.type}")
        }
        if (supplied.holdPriority == true && (intent !in actionIntents || prompt.type != GREMessageType.ActionsAvailableReq_695e)) {
            return inexpressible("holdPriority applies to an action offered at priority, not $intent on ${prompt.type}")
        }
        return when (intent) {
            in actionIntents -> offeredAction(supplied, prompt)
            "pass" ->
                if (prompt.type == GREMessageType.PayCostsReq_695e && prompt.payCostsReq.hasEffectCostReq()) {
                    inexpressible("pass finishes a mana payment, not an effect cost")
                } else {
                    decision(SimDecision.PassPriority)
                }
            "cancel" -> decision(SimDecision.CancelAction)
            "keep_hand" -> decision(SimDecision.KeepHand)
            "choose_starting_player" -> SuppliedMapping.StartingPlayer
            "target" -> targets(supplied, prompt)
            "submit_targets" -> decision(SimDecision.SubmitTargets)
            "attack" -> attackers(supplied, prompt.declareAttackersReq)
            "submit_attackers" -> decision(SimDecision.SubmitAttackers)
            "block" -> blocks(supplied)
            "submit_blockers" -> decision(SimDecision.SubmitBlockers)
            "select_n" -> decision(SimDecision.SelectN(supplied.targets))
            "pay_cost" -> decision(SimDecision.EffectCost(supplied.targets))
            "order" -> decision(SimDecision.Order(supplied.targets))
            "search" -> search(supplied, prompt)
            "modal" -> modal(supplied)
            "mana_type" -> manaTypes(supplied)
            "numeric" -> numeric(supplied, prompt)
            "optional_cost" -> optionalCost(supplied, prompt)
            "alternate_cost" -> alternateCost(supplied, prompt)
            "optional_action" -> supplied.accept?.let { decision(SimDecision.OptionalAction(it)) } ?: missing(intent, "accept")
            "auto_tap" -> autoTap(supplied, prompt)
            "distribute" -> distribute(supplied, prompt)
            "select_replacement" -> replacement(supplied, prompt)
            else -> inexpressible("intent '$intent' has no supplied-decision mapping")
        }
    }

    private fun offeredAction(
        supplied: SuppliedDecision,
        prompt: GREToClientMessage,
    ): SuppliedMapping {
        val card = supplied.card ?: return missing(supplied.intent, "card")
        val offers =
            if (prompt.type == GREMessageType.PayCostsReq_695e) {
                prompt.payCostsReq.paymentActions.actionsList
            } else {
                prompt.actionsAvailableReq.actionsList
            }
        val matches =
            offers
                .filter { action ->
                    action.instanceId == card &&
                        (supplied.abilityGrpId == null || action.abilityGrpId == supplied.abilityGrpId) &&
                        (supplied.alternativeGrpId == null || action.alternativeGrpId == supplied.alternativeGrpId) &&
                        CopilotProposalRealizer.realize(SimDecision.PerformAction(action), prompt.type, seat = 0).intent == supplied.intent
                }.distinct()
        val offered =
            matches.singleOrNull()
                ?: if (prompt.hasPayCostsReq() && supplied.abilityGrpId == null) {
                    matches.singleOrNull { it.actionType == ActionType.MakePayment }
                } else {
                    null
                }
        if (offered != null) return decision(SimDecision.PerformAction(offered, holdPriority = supplied.holdPriority == true))
        return when (matches.size) {
            0 -> inexpressible("prompt offers no ${supplied.intent} action for card $card")
            else ->
                inexpressible(
                    "${matches.size} offered ${supplied.intent} actions match card $card; supply abilityGrpId or alternativeGrpId",
                )
        }
    }

    private fun targets(
        supplied: SuppliedDecision,
        prompt: GREToClientMessage,
    ): SuppliedMapping {
        if (supplied.targetGroups.isNotEmpty() && supplied.targets.isNotEmpty()) {
            return inexpressible("target takes targets or targetGroups, not both")
        }
        if (supplied.targetGroups.isNotEmpty()) {
            val groups =
                supplied.targetGroups.entries.associate { (key, ids) ->
                    (key.toIntOrNull() ?: return inexpressible("targetGroups key '$key' is not a targetIdx")) to ids
                }
            return decision(SimDecision.SelectTargets(groups))
        }
        if (supplied.targets.isEmpty()) return missing("target", "targets or targetGroups")
        val group =
            prompt.selectTargetsReq.targetsList.singleOrNull()
                ?: return inexpressible("prompt has ${prompt.selectTargetsReq.targetsCount} target groups; supply targetGroups")
        return decision(SimDecision.SelectTargets(mapOf(group.targetIdx to supplied.targets)))
    }

    private fun attackers(
        supplied: SuppliedDecision,
        request: DeclareAttackersReq,
    ): SuppliedMapping {
        val committed = CombatDeclarationDiff.committedRecipients(request)
        val recipients = mutableMapOf<Int, DamageRecipient>()
        for ((attackerId, recipientId) in supplied.attackRecipients) {
            if (attackerId !in supplied.targets) return inexpressible("Defender supplied for unselected attacker $attackerId")
            if (attackerId in recipients) return inexpressible("Multiple defenders supplied for $attackerId")
            val selected = committed[attackerId]
            if (selected != null && selected.recipientId != recipientId) {
                return inexpressible("Defender $recipientId differs from the committed defender for $attackerId")
            }
            recipients[attackerId] =
                selected
                    ?: request.offeredRecipients(attackerId).singleOrNull { it.recipientId == recipientId }
                    ?: return inexpressible("Defender $recipientId is unavailable for $attackerId")
        }
        return decision(SimDecision.DeclareAttackers(supplied.targets, recipients))
    }

    private fun blocks(supplied: SuppliedDecision): SuppliedMapping {
        if (supplied.blocks.isEmpty()) return decision(SimDecision.DeclareNoBlockers)
        val blocks = supplied.blocks.distinct()
        val byBlocker = blocks.groupBy { it.blocker }
        byBlocker.entries.firstOrNull { it.value.size > 1 }?.let {
            return inexpressible("block assigns blocker ${it.key} to several attackers, which the decision vocabulary does not carry")
        }
        return decision(SimDecision.DeclareBlockers(blocks.associate { it.blocker to it.attacker }))
    }

    private fun search(
        supplied: SuppliedDecision,
        prompt: GREToClientMessage,
    ): SuppliedMapping =
        if (prompt.type == GREMessageType.SearchFromGroupsReq_695e) {
            inexpressible("search over grouped options needs a group id, which the decision vocabulary does not carry")
        } else {
            decision(SimDecision.Search(supplied.targets))
        }

    private fun modal(supplied: SuppliedDecision): SuppliedMapping {
        val ctoId = supplied.ctoId ?: return missing("modal", "ctoId")
        if (supplied.modalGrpIds.isEmpty()) return missing("modal", "modalGrpIds")
        return decision(SimDecision.ModalChoice(ctoId, supplied.modalGrpIds))
    }

    private fun manaTypes(supplied: SuppliedDecision): SuppliedMapping {
        if (supplied.manaTypes.isEmpty()) return missing("mana_type", "manaTypes")
        val choices =
            supplied.manaTypes.map { choice ->
                val color =
                    ManaColor.entries.firstOrNull { it.name == choice.color && it != ManaColor.UNRECOGNIZED }
                        ?: return inexpressible("mana color '${choice.color}' is not a ManaColor")
                choice.ctoId to color
            }
        return decision(SimDecision.ManaTypeChoices(choices))
    }

    /** Pays the cost on the named optional-cost row with that row's type, or declines it with `ctoId` 0. */
    private fun optionalCost(
        supplied: SuppliedDecision,
        prompt: GREToClientMessage,
    ): SuppliedMapping {
        val ctoId = supplied.ctoId ?: return missing("optional_cost", "ctoId")
        val rows = prompt.castingTimeOptionsReq.castingTimeOptionReqList
        if (ctoId == 0) {
            return if (rows.any { it.castingTimeOptionType == CastingTimeOptionType.Done }) {
                decision(SimDecision.OptionalCost.DECLINE)
            } else {
                inexpressible("optional_cost ctoId 0 declines a Done row, which the prompt does not offer")
            }
        }
        val row = rows.firstOrNull { it.ctoId == ctoId } ?: return inexpressible("prompt offers no row with ctoId $ctoId")
        return when (row.castingTimeOptionType) {
            in SimDecision.OptionalCost.TYPES -> decision(SimDecision.OptionalCost(ctoId, row.castingTimeOptionType))
            CastingTimeOptionType.ChooseOrCost ->
                inexpressible("ctoId $ctoId is a ChooseOrCost row; answer it with alternate_cost and the branch in targets")
            else -> inexpressible("ctoId $ctoId is a ${row.castingTimeOptionType} row, not an optional cost")
        }
    }

    /** Chooses one branch of the named `ChooseOrCost` row by its offered `selectNReq` id. */
    private fun alternateCost(
        supplied: SuppliedDecision,
        prompt: GREToClientMessage,
    ): SuppliedMapping {
        val ctoId = supplied.ctoId ?: return missing("alternate_cost", "ctoId")
        val branch = supplied.targets.singleOrNull() ?: return missing("alternate_cost", "one branch id in targets")
        val row =
            prompt.castingTimeOptionsReq.castingTimeOptionReqList
                .firstOrNull { it.ctoId == ctoId && it.castingTimeOptionType == CastingTimeOptionType.ChooseOrCost }
                ?: return inexpressible("prompt offers no ChooseOrCost row with ctoId $ctoId")
        if (branch !in row.selectNReq.idsList) {
            return inexpressible("ChooseOrCost row $ctoId offers branches ${row.selectNReq.idsList}, not $branch")
        }
        return decision(SimDecision.AlternateCost(ctoId, branch))
    }

    private fun autoTap(
        supplied: SuppliedDecision,
        prompt: GREToClientMessage,
    ): SuppliedMapping {
        val index = supplied.ctoId ?: return missing("auto_tap", "ctoId")
        val offered = prompt.payCostsReq.autoTapActionsReq.autoTapSolutionsCount
        if (index !in 0 until offered) return inexpressible("auto_tap solution $index is not among the $offered the prompt offers")
        return decision(SimDecision.AutoTapPayment(index))
    }

    private fun numeric(
        supplied: SuppliedDecision,
        prompt: GREToClientMessage,
    ): SuppliedMapping {
        val value = supplied.numericValue ?: return missing("numeric", "numericValue")
        if (prompt.type == GREMessageType.NumericInputReq_695e) return decision(SimDecision.NumericInput(value))
        val ctoId = supplied.ctoId ?: return missing("numeric on ${prompt.type}", "ctoId")
        return decision(SimDecision.CastingTimeX(ctoId, value))
    }

    /** An empty distribution leaves a division with no per-target minimum (a prevention shield) to the game. */
    private fun distribute(
        supplied: SuppliedDecision,
        prompt: GREToClientMessage,
    ): SuppliedMapping {
        if (supplied.distribution.isEmpty()) {
            if (prompt.distributionReq.minPerTarget == 0) return decision(SimDecision.Distribution(emptyMap()))
            return missing("distribute", "distribution")
        }
        supplied.distribution
            .groupBy { it.instanceId }
            .entries
            .firstOrNull { it.value.size > 1 }
            ?.let { return inexpressible("distribute lists instance ${it.key} more than once") }
        return decision(SimDecision.Distribution(supplied.distribution.associate { it.instanceId to it.amount }))
    }

    private fun replacement(
        supplied: SuppliedDecision,
        prompt: GREToClientMessage,
    ): SuppliedMapping {
        val id = supplied.replacementEffectId ?: return missing("select_replacement", "replacementEffectId")
        val row =
            prompt.selectReplacementReq.replacementsList.firstOrNull { it.replacementEffectId == id }
                ?: return inexpressible("prompt offers no replacement with replacementEffectId $id")
        return decision(SimDecision.SelectReplacement(row))
    }

    private fun decision(decision: SimDecision): SuppliedMapping = SuppliedMapping.Decision(decision)

    private fun missing(
        intent: String,
        field: String,
    ): SuppliedMapping = inexpressible("$intent needs $field")

    private fun inexpressible(reason: String): SuppliedMapping = SuppliedMapping.Inexpressible(reason)
}

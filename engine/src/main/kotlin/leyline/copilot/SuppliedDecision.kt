package leyline.copilot

import kotlinx.serialization.Serializable
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/**
 * A decision chosen by the caller for a seat's pending prompt, written in the
 * [CopilotProposal] vocabulary. [CopilotProposalService.realize] maps it onto
 * the decision type [CopilotProposalRealizer] already encodes, so a supplied
 * decision and the equivalent Forge-AI decision produce the same responses.
 *
 * [intent] takes the proposal's verbs. Ids are instance ids unless named
 * otherwise. `auto_tap` reads the solution index from [ctoId], as the
 * proposal reports it.
 */
@Serializable
data class SuppliedDecision(
    val intent: String,
    /** Instance id of the acting card for play_land / cast / activate / perform. */
    val card: Int? = null,
    val abilityGrpId: Int? = null,
    val alternativeGrpId: Int? = null,
    /** Selected ids for target (one target group), attack, select_n, pay_cost, search, order. */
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
            "alternate_cost" to "the chosen branch of an alternate cost",
            "group" to "the cards placed in each group",
            "assign_damage" to "per-recipient damage assignments with their bounds",
            "card_name" to "a card name",
            "mulligan" to "a mulligan decision other than keep_hand",
        )

    private val promptFor =
        buildMap {
            actionIntents.forEach { put(it, GREMessageType.ActionsAvailableReq_695e) }
            put("pass", GREMessageType.ActionsAvailableReq_695e)
            put("target", GREMessageType.SelectTargetsReq_695e)
            put("submit_targets", GREMessageType.SelectTargetsReq_695e)
            put("attack", GREMessageType.DeclareAttackersReq_695e)
            put("submit_attackers", GREMessageType.DeclareAttackersReq_695e)
            put("block", GREMessageType.DeclareBlockersReq_695e)
            put("submit_blockers", GREMessageType.DeclareBlockersReq_695e)
            put("select_replacement", GREMessageType.SelectReplacementReq_695e)
            put("choose_starting_player", GREMessageType.ChooseStartingPlayerReq_695e)
        }

    @Suppress("CyclomaticComplexMethod")
    fun map(
        supplied: SuppliedDecision,
        prompt: GREToClientMessage,
    ): SuppliedMapping {
        val intent = supplied.intent
        inexpressibleIntents[intent]?.let { return inexpressible("$intent needs $it, which the decision vocabulary does not carry") }
        promptFor[intent]?.let { expected ->
            if (prompt.type != expected) return inexpressible("$intent answers $expected, not ${prompt.type}")
        }
        return when (intent) {
            in actionIntents -> offeredAction(supplied, prompt)
            "pass" -> decision(SimDecision.PassPriority)
            "cancel" -> decision(SimDecision.CancelAction)
            "keep_hand" -> decision(SimDecision.KeepHand)
            "choose_starting_player" -> SuppliedMapping.StartingPlayer
            "target" -> targets(supplied, prompt)
            "submit_targets" -> decision(SimDecision.SubmitTargets)
            "attack" -> decision(SimDecision.DeclareAttackers(supplied.targets))
            "submit_attackers" -> decision(SimDecision.SubmitAttackers)
            "block" -> blocks(supplied)
            "submit_blockers" -> decision(SimDecision.SubmitBlockers)
            "select_n" -> decision(SimDecision.SelectN(supplied.targets))
            "pay_cost" -> decision(SimDecision.EffectCost(supplied.targets))
            "order" -> decision(SimDecision.Order(supplied.targets))
            "search" -> search(supplied, prompt)
            "modal" -> modal(supplied)
            "mana_type" -> manaTypes(supplied)
            "numeric" -> numeric(supplied)
            "optional_cost" -> supplied.ctoId?.let { decision(SimDecision.OptionalCost(it)) } ?: missing(intent, "ctoId")
            "optional_action" -> supplied.accept?.let { decision(SimDecision.OptionalAction(it)) } ?: missing(intent, "accept")
            "auto_tap" -> supplied.ctoId?.let { decision(SimDecision.AutoTapPayment(it)) } ?: missing(intent, "ctoId")
            "distribute" -> distribute(supplied)
            "select_replacement" -> replacement(supplied, prompt)
            else -> inexpressible("intent '$intent' has no supplied-decision mapping")
        }
    }

    private fun offeredAction(
        supplied: SuppliedDecision,
        prompt: GREToClientMessage,
    ): SuppliedMapping {
        val card = supplied.card ?: return missing(supplied.intent, "card")
        val matches =
            prompt.actionsAvailableReq.actionsList
                .filter { action ->
                    action.instanceId == card &&
                        (supplied.abilityGrpId == null || action.abilityGrpId == supplied.abilityGrpId) &&
                        (supplied.alternativeGrpId == null || action.alternativeGrpId == supplied.alternativeGrpId) &&
                        CopilotProposalRealizer.realize(SimDecision.PerformAction(action), prompt.type, seat = 0).intent == supplied.intent
                }.distinct()
        return when (matches.size) {
            1 -> decision(SimDecision.PerformAction(matches.single()))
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

    private fun blocks(supplied: SuppliedDecision): SuppliedMapping {
        if (supplied.blocks.isEmpty()) return decision(SimDecision.DeclareNoBlockers)
        val byBlocker = supplied.blocks.groupBy { it.blocker }
        byBlocker.entries.firstOrNull { it.value.size > 1 }?.let {
            return inexpressible("block assigns blocker ${it.key} to several attackers, which the decision vocabulary does not carry")
        }
        return decision(SimDecision.DeclareBlockers(supplied.blocks.associate { it.blocker to it.attacker }))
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

    private fun numeric(supplied: SuppliedDecision): SuppliedMapping {
        val value = supplied.numericValue ?: return missing("numeric", "numericValue")
        val ctoId = supplied.ctoId
        return decision(if (ctoId != null) SimDecision.CastingTimeX(ctoId, value) else SimDecision.NumericInput(value))
    }

    private fun distribute(supplied: SuppliedDecision): SuppliedMapping {
        if (supplied.distribution.isEmpty()) return missing("distribute", "distribution")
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

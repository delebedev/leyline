package leyline.copilot

import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.CounterPair
import wotc.mtgo.gre.external.messaging.Messages.DamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.GroupType
import wotc.mtgo.gre.external.messaging.Messages.GroupingContext
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.OrderingType
import wotc.mtgo.gre.external.messaging.Messages.ReplacementEffect
import wotc.mtgo.gre.external.messaging.Messages.SubZoneType
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

internal typealias TargetGroupSelections = Map<Int, List<Int>>

/**
 * Backend-neutral description of the response the Forge-AI decision brain
 * ([ForgeAiPolicy]) would submit for a pending prompt. It carries just enough
 * to (a) submit through the headless harness (simclient) and (b) translate to
 * an autoplay intent proposal for the live client — without pinning either
 * consumer to the other's submit machinery.
 *
 * Lives in main (not the harness source set) because two consumers depend on
 * it: the simclient volume engine and the copilot proposal surface. The submit
 * side ([leyline.tooling.simclient.SimDecisionSubmitter]) stays in the harness.
 */
internal sealed interface SimDecision {
    val kind: String

    /** Performs one offered [action]; [holdPriority] asks to keep priority after it. */
    data class PerformAction(
        val action: Action,
        val holdPriority: Boolean = false,
    ) : SimDecision {
        override val kind: String = "perform:${action.actionType.name}"
    }

    data class SelectTargets(
        /** Desired ids grouped by the target request's targetIdx. */
        val targetGroups: TargetGroupSelections,
    ) : SimDecision {
        val targetInstanceIds: List<Int> get() = targetGroups.values.flatten()

        /** The group for a one-tap host response. */
        val targetIdx: Int get() = targetGroups.keys.singleOrNull() ?: 0

        override val kind: String = "select-targets"
    }

    /** Un-toggle already-committed targets (Unselect taps) in an iterative SelectTargetsReq. */
    data class UnselectTargets(
        val targetGroups: TargetGroupSelections,
    ) : SimDecision {
        val targetInstanceIds: List<Int> get() = targetGroups.values.flatten()
        val targetIdx: Int get() = targetGroups.keys.singleOrNull() ?: 0

        override val kind: String = "unselect-targets"
    }

    /** Finalize target declaration — answers the re-prompt after selection. */
    data object SubmitTargets : SimDecision {
        override val kind: String = "submit-targets"
    }

    /** [useArbitrary] other than `None` asks the game to order triggers itself, with `ids=[0]`. */
    data class SelectN(
        val selectedInstanceIds: List<Int>,
        val useArbitrary: OrderingType = OrderingType.None_a754,
    ) : SimDecision {
        override val kind: String = "select-n"
    }

    data class Order(
        val orderedInstanceIds: List<Int>,
    ) : SimDecision {
        override val kind: String = "order"
    }

    data class Search(
        val itemsFound: List<Int>,
    ) : SimDecision {
        override val kind: String = "search"
    }

    data class GroupedSearch(
        val groupId: Int,
        val itemsFound: List<Int>,
        val maxSelect: Int,
    ) : SimDecision {
        override val kind: String = "grouped-search:$groupId"
    }

    /**
     * A `GroupResp` with one row per request group specification, in order, each labelled with
     * its specification's zone and subzone and answered with the request's group type.
     */
    data class GroupRows(
        val rows: List<GroupRow>,
        val groupType: GroupType,
        /** The row that shows the choice: the cards put on the bottom, or the pile chosen. */
        val choiceRow: Int = 1,
    ) : SimDecision {
        override val kind: String = "group-rows:${rows.size}"
    }

    data class GroupRow(
        val instanceIds: List<Int>,
        val zoneType: ZoneType,
        val subZoneType: SubZoneType,
    )

    /** Cards found in several groups of one grouped search, one row per group in request order. */
    data class GroupedSearchAcrossGroups(
        val rows: List<GroupedSearch>,
    ) : SimDecision {
        override val kind: String = "grouped-search-across:${rows.joinToString("+") { it.groupId.toString() }}"
    }

    /** Find nothing in a grouped search that offers no groups: a response carrying no groups. */
    data object GroupedSearchFindNothing : SimDecision {
        override val kind: String = "grouped-search-find-nothing"
    }

    /** Echo one complete published replacement row for a SelectReplacementReq. */
    data class SelectReplacement(
        val replacement: ReplacementEffect,
    ) : SimDecision {
        override val kind: String = "select-replacement"
    }

    data class EffectCost(
        val selectedInstanceIds: List<Int>,
    ) : SimDecision {
        override val kind: String = "effect-cost"
    }

    /** Counters chosen from a SelectCountersReq: per object and counter type, how many. */
    data class SelectCounters(
        val selections: List<CounterPair>,
    ) : SimDecision {
        override val kind: String = "select-counters"
    }

    /** Confirm one of the auto-tap mana-payment solutions a PayCostsReq offers. */
    data class AutoTapPayment(
        val solutionIndex: Int,
    ) : SimDecision {
        override val kind: String = "auto-tap-payment"
    }

    /** Keep the current hand at a MulliganReq (AcceptHand). */
    data object KeepHand : SimDecision {
        override val kind: String = "keep-hand"
    }

    data class GroupTop(
        val instanceIds: List<Int>,
    ) : SimDecision {
        override val kind: String = "group-top"
    }

    data class GroupAway(
        val awayInstanceIds: List<Int>,
        val allInstanceIds: List<Int>,
        val context: GroupingContext,
    ) : SimDecision {
        override val kind: String = "group-away"
    }

    data class OptionalAction(
        val accept: Boolean,
    ) : SimDecision {
        override val kind: String = "optional-action"
    }

    /**
     * Pays the optional cost on row [ctoId], answered with the row's own [type]
     * (protocol: CastingTimeOptionsReq.resp-cost-type). [DECLINE] answers `Done`.
     */
    data class OptionalCost(
        val ctoId: Int,
        val type: CastingTimeOptionType,
    ) : SimDecision {
        override val kind: String = "optional-cost"

        companion object {
            /** Declines the optional cost: `ctoId` 0, answered with the `Done` row. */
            val DECLINE = OptionalCost(0, CastingTimeOptionType.Done)

            /** Row types of the optional-cost family; each answer repeats its row's type. */
            val TYPES =
                setOf(
                    CastingTimeOptionType.Kicker,
                    CastingTimeOptionType.AdditionalCost,
                    CastingTimeOptionType.Bargain,
                    CastingTimeOptionType.Casualty,
                )
        }
    }

    data class CastingTimeX(
        val ctoId: Int,
        val value: Int,
    ) : SimDecision {
        override val kind: String = "casting-time-x"
    }

    data class ModalChoice(
        val ctoId: Int,
        val selectedGrpIds: List<Int>,
    ) : SimDecision {
        override val kind: String = "modal-choice"
    }

    /**
     * Required cast-time branch pick for an alternate additional cost
     * ("discard a card **or** pay 3 life"). [optionIndex] is the offered
     * `selectNReq` id, which indexes the branch — not a ctoId.
     */
    data class AlternateCost(
        val ctoId: Int,
        val optionIndex: Int,
    ) : SimDecision {
        override val kind: String = "alternate-cost"
    }

    data class ManaTypeChoices(
        val choicesByCtoId: List<Pair<Int, ManaColor>>,
    ) : SimDecision {
        override val kind: String = "mana-type"
    }

    data class NumericInput(
        val value: Int,
    ) : SimDecision {
        override val kind: String = "numeric-input"
    }

    /** A card name for a card-name text-input prompt. */
    data class CardName(
        val name: String,
    ) : SimDecision {
        override val kind: String = "card-name"
    }

    data class Distribution(
        val amountsByInstanceId: Map<Int, Int>,
    ) : SimDecision {
        override val kind: String = "distribution"
    }

    data class AssignDamage(
        val assigners: List<DamageAssignerDecision>,
    ) : SimDecision {
        override val kind: String = "assign-damage"
    }

    data class DamageAssignerDecision(
        val instanceId: Int,
        val totalDamage: Int,
        val assignments: List<DamageAssignmentDecision>,
    )

    data class DamageAssignmentDecision(
        val instanceId: Int,
        val minDamage: Int,
        val maxDamage: Int,
        val assignedDamage: Int,
    )

    data object DeclareAllAttackers : SimDecision {
        override val kind: String = "declare-all-attackers"
    }

    data class DeclareAttackers(
        val attackerInstanceIds: List<Int>,
        val recipients: Map<Int, DamageRecipient> = emptyMap(),
    ) : SimDecision {
        override val kind: String = "declare-attackers"
    }

    data class DeclareBlockers(
        val assignments: Map<Int, Int>,
    ) : SimDecision {
        override val kind: String = "declare-blockers"
    }

    data object DeclareNoBlockers : SimDecision {
        override val kind: String = "declare-no-blockers"
    }

    /** Un-toggle a committed blocker (empty selection entry in the resp). */
    data class UndeclareBlocker(
        val blockerInstanceId: Int,
    ) : SimDecision {
        override val kind: String = "undeclare-blocker"
    }

    /** Finalize attack declaration — answers the re-prompt after selection. */
    data object SubmitAttackers : SimDecision {
        override val kind: String = "submit-attackers"
    }

    /** Finalize block declaration — answers the re-prompt after selection. */
    data object SubmitBlockers : SimDecision {
        override val kind: String = "submit-blockers"
    }

    data object CancelAction : SimDecision {
        override val kind: String = "cancel-action"
    }

    data object PassPriority : SimDecision {
        override val kind: String = "pass-priority"
    }
}

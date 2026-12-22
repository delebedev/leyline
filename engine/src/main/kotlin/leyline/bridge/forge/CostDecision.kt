package leyline.bridge.forge

import com.google.common.collect.Lists
import forge.game.GameEntityCounterTable
import forge.game.card.*
import forge.game.cost.*
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import forge.player.HumanCostDecision
import forge.player.PlayerControllerHuman
import forge.util.*
import leyline.bridge.handoff.GatherCounterType
import leyline.bridge.handoff.GatherCountersSourceValue
import leyline.bridge.handoff.GatherCountersWindowInput
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.handoff.PayCostsPromptSourceInput
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.toCandidateRefs
import org.slf4j.LoggerFactory

/**
 * Web-based cost decision maker: routes interactive cost choices through the
 * [InteractivePromptBridge] instead of desktop Input* classes.
 *
 * Extends Forge's [HumanCostDecision]; cost families pay through shared
 * controller choice hooks and inherit the Forge visitors. The grounded
 * Hopeful Initiate counter row uses the match-scoped GatherCounters seam;
 * unsupported counter costs retain Forge's residual chooser below.
 */
class CostDecision(
    private val controller: PlayerControllerHuman,
    p: Player,
    sa: SpellAbility,
    effect: Boolean,
    private val bridge: InteractivePromptBridge,
    orString: String? = null,
) : HumanCostDecision(controller, p, sa, effect, orString) {
    companion object {
        @Suppress("UnusedPrivateProperty")
        private val log = LoggerFactory.getLogger(CostDecision::class.java)
    }

    /**
     * "Remove all [counters] from this": Forge confirms through a desktop input,
     * so the confirmation goes to [PlayerControllerHuman.confirmPayment] like the
     * fixed-amount branch. Every counter of the named kind comes off; none at all
     * is a valid payment of zero, as in Forge's own decision. Forge scripts
     * always name the kind for an "All" cost.
     */
    override fun visit(cost: CostRemoveCounter): PaymentDecision? {
        val counter = cost.counter
        if (!cost.payCostFromSource() || cost.amount != "All" || counter == null) return super.visit(cost)
        val prompt = Localizer.getInstance().getMessage("lblRemoveAllCountersConfirm") + " (${counter.name})"
        if (!controller.confirmPayment(cost, prompt, ability)) return null
        val counterTable = GameEntityCounterTable()
        counterTable.put(null, source, counter, source.getCounters(counter))
        return PaymentDecision.counters(counterTable)
    }

    override fun visit(cost: CostRemoveAnyCounter): PaymentDecision? {
        if (isGroundedGatherCounters(cost)) return gatherCounters(cost)
        return visitResidualCounterCost(cost)
    }

    private fun gatherCounters(cost: CostRemoveAnyCounter): PaymentDecision? {
        val c = cost.getAbilityAmount(ability)
        val list =
            CardLists
                .getValidCards(
                    player.getCardsIn(ZoneType.Battlefield),
                    cost.type.split(";").toTypedArray(),
                    player,
                    source,
                    ability,
                ).filter { card ->
                    card.controller == player &&
                        card.isCreature &&
                        card.canRemoveCounters(CounterEnumType.P1P1) &&
                        card.getCounters(CounterEnumType.P1P1) > 0
                }
        if (list.isEmpty() || list.sumOf { it.getCounters(CounterEnumType.P1P1) } < c) return null
        val root = ability.rootAbility
        val window =
            GatherCountersWindowInput(
                promptSource =
                    PayCostsPromptSourceInput.StackAbility(
                        forgeAbilityId = ability.id,
                        sourceForgeCardId = ForgeCardId(root.hostCard.id),
                        abilityIdentity =
                            checkNotNull(
                                bridge.resolveAbilityIdentity(root),
                            ) { "GatherCounters ability identity is unavailable" },
                        targetForgeCardIds =
                            root.targets
                                ?.targetCards
                                .orEmpty()
                                .map { ForgeCardId(it.id) },
                    ),
                sources = list.map { GatherCountersSourceValue(ForgeCardId(it.id), it.getCounters(CounterEnumType.P1P1)) },
                amountToGather = c,
                counterType = GatherCounterType.P1P1,
            )
        val result = bridge.requestGatherCounters(window, list.toList())
        if (result.isEmpty) return null
        val counterTable = GameEntityCounterTable()
        result.payments.forEach { payment ->
            counterTable.put(null, payment.handle, CounterEnumType.P1P1, payment.amount)
        }
        return PaymentDecision.counters(counterTable)
    }

    private fun isGroundedGatherCounters(cost: CostRemoveAnyCounter): Boolean {
        val root = ability.rootAbility
        return cost.getAbilityAmount(ability) == 2 &&
            cost.counter == CounterEnumType.P1P1 &&
            cost.type == "Creature" &&
            !cost.payCostFromSource() &&
            !root.isSpell &&
            root.isActivatedAbility()
    }

    private fun visitResidualCounterCost(cost: CostRemoveAnyCounter): PaymentDecision? {
        var c = cost.getAbilityAmount(ability)
        // A "CARDNAME" cost names the source itself; it is not a valid-card filter.
        var list: CardCollectionView =
            if (cost.payCostFromSource()) {
                CardCollection(source)
            } else {
                CardLists.getValidCards(
                    player.getCardsIn(ZoneType.Battlefield),
                    cost.type.split(";").toTypedArray(),
                    player,
                    source,
                    ability,
                )
            }
        list = CardLists.filter(list, CardPredicates.hasCounters())
        if (list.isEmpty()) return null

        val counterTable = GameEntityCounterTable()
        while (c > 0) {
            if (cost.payCostFromSource()) {
                // The source is the only candidate: no card to choose.
                val card = list.first()
                val cType = counterTypeToRemove(cost, card, counterTable) ?: return null
                if (!card.canRemoveCounters(cType) || card.getCounters(cType) <= counterTable.get(null, card, cType)) {
                    return null
                }
                counterTable.put(null, card, cType, 1)
                c--
                continue
            }
            val labels =
                list.map { card ->
                    val counterStr = card.counters.entrySet().joinToString(", ") { "${it.element.name}: ${it.count}" }
                    "${card.name} ($counterStr)"
                }
            val refs = list.toCandidateRefs()
            // Inline prompt: labels need per-card counter counts, which the
            // shared card-selection helpers do not expose.
            val request =
                PromptRequest(
                    promptType = "choose_cards",
                    message =
                        Localizer.getInstance().getMessage(
                            "lblRemoveNTargetCounterFromCardPayCostSelect",
                            c.toString(),
                            if (cost.counter != null) " ${cost.counter.name.lowercase()}" else "",
                            cost.descriptiveType,
                        ),
                    options = labels,
                    min = 1,
                    max = 1,
                    defaultIndex = 0,
                    candidateRefs = refs,
                    route = ResolvedPromptRoute.CompatibilityCostSelection(PromptSemantic.Generic),
                )
            val selection = bridge.requestCompatibilityCostSelection(request, list.toList(), ability)
            val card =
                selection.optionIndices
                    .firstOrNull()
                    ?.takeIf { it in list.indices }
                    ?.let(list::get) ?: return null

            val cType = counterTypeToRemove(cost, card, counterTable)
            if (cType == null || !card.canRemoveCounters(cType)) return null
            if (card.getCounters(cType) <= counterTable.get(null, card, cType)) return null

            counterTable.put(null, card, cType, 1)
            c--
        }
        return PaymentDecision.counters(counterTable)
    }

    /** The counter type to remove next from [card]; asks only when it still holds several kinds. */
    private fun counterTypeToRemove(
        cost: CostRemoveAnyCounter,
        card: Card,
        counterTable: GameEntityCounterTable,
    ): CounterType? {
        if (cost.counter != null) return cost.counter
        val remaining = counterTable.filterToRemove(card).elementSet()
        return when (remaining.size) {
            0 -> null
            1 -> remaining.first()
            else ->
                controller.chooseCounterType(
                    Lists.newArrayList(remaining),
                    ability,
                    Localizer.getInstance().getMessage("lblSelectCountersTypeToRemove"),
                    null,
                )
        }
    }
}

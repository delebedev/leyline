package leyline.bridge.forge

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
import leyline.bridge.handoff.GatherCountersPayment
import leyline.bridge.handoff.GatherCountersSourceValue
import leyline.bridge.handoff.GatherCountersWindowInput
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.types.ForgeCardId
import org.slf4j.LoggerFactory

/**
 * Web-based cost decision maker: routes interactive cost choices through the
 * [InteractivePromptBridge] instead of desktop Input* classes.
 *
 * Extends Forge's [HumanCostDecision]; cost families pay through shared
 * controller choice hooks and inherit the Forge visitors. Counters removed
 * from among permanents use the match-scoped GatherCounters seam.
 */
class CostDecision(
    private val controller: PlayerControllerHuman,
    p: Player,
    sa: SpellAbility,
    effect: Boolean,
    private val bridge: InteractivePromptBridge,
    orString: String? = null,
    /** The stack ability being paid for; a resolving trigger is on the stack under its wrapper's id. */
    private val forgeAbilityId: Int = sa.id,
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

    /**
     * "Exile all cards from your [zone]": Forge confirms a zone that holds other cards through a
     * desktop input, so the confirmation goes to [PlayerControllerHuman.confirmPayment] instead.
     * The cards are the ones Forge's own decision pays with.
     */
    override fun visit(cost: CostExile): PaymentDecision? {
        if (cost.type != "All") return super.visit(cost)
        val cards = CardCollection(if (cost.zoneRestriction != 1) player.game.getCardsIn(cost.from) else player.getCardsIn(cost.from))
        val prompt =
            Localizer.getInstance().getMessage(
                "lblExileNCardsFromYourZone",
                cards.size,
                cost.from.first().translatedName,
            )
        return if (controller.confirmPayment(cost, prompt, ability)) PaymentDecision.card(cards) else null
    }

    /**
     * "Remove N counters from among permanents you control" is one GatherCounters request:
     * the player gives an amount per permanent. A cost that names its own source has no
     * permanent to choose, and an amount of zero removes nothing, so neither asks.
     */
    override fun visit(cost: CostRemoveAnyCounter): PaymentDecision? {
        val amount = cost.getAbilityAmount(ability)
        val counterTable = GameEntityCounterTable()
        if (amount == 0) return PaymentDecision.counters(counterTable)
        val candidates: CardCollectionView =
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
        val removable =
            candidates
                .associateWith { card -> removableCounters(cost, card) }
                .filterValues { it.isNotEmpty() }
        if (removable.values.sumOf { it.values.sum() } < amount) return null
        val payments =
            if (cost.payCostFromSource()) {
                listOf(GatherCountersPayment(source, amount))
            } else {
                gatherCounters(cost, amount, removable)
            }
        if (payments.isEmpty()) return null
        for ((card, count) in payments) {
            removeCounters(card, count, removable.getValue(card), counterTable)
        }
        return PaymentDecision.counters(counterTable)
    }

    /** What [cost] can remove from [card], per counter kind, as Forge's own payability check counts it. */
    private fun removableCounters(
        cost: CostRemoveAnyCounter,
        card: Card,
    ): Map<CounterType, Int> =
        card.counters
            .entrySet()
            .filter { (cost.counter == null || it.element == cost.counter) && card.canRemoveCounters(it.element) }
            .associate { it.element to it.count }

    private fun gatherCounters(
        cost: CostRemoveAnyCounter,
        amount: Int,
        removable: Map<Card, Map<CounterType, Int>>,
    ): List<GatherCountersPayment> =
        bridge
            .requestGatherCounters(
                GatherCountersWindowInput(
                    promptSource = payCostsPromptSource(ability, bridge::resolveAbilityIdentity, forgeAbilityId),
                    sources = removable.map { (card, kinds) -> GatherCountersSourceValue(ForgeCardId(card.id), kinds.values.sum()) },
                    amountToGather = amount,
                    counterType =
                        when (cost.counter) {
                            CounterEnumType.P1P1 -> GatherCounterType.P1P1
                            CounterEnumType.LOYALTY -> GatherCounterType.LOYALTY
                            else -> GatherCounterType.OTHER
                        },
                ),
                removable.keys.toList(),
            ).payments

    /**
     * Takes [count] counters off [card] into [counterTable]. The gathered amount does not name
     * a kind, so a card holding several asks for one counter at a time until the rest is forced.
     */
    private fun removeCounters(
        card: Card,
        count: Int,
        removable: Map<CounterType, Int>,
        counterTable: GameEntityCounterTable,
    ) {
        val left = removable.toMutableMap()
        for (owed in count downTo 1) {
            val kind =
                if (left.size == 1 || left.values.sum() == owed) {
                    left.keys.first()
                } else {
                    controller.chooseCounterType(
                        left.keys.toList(),
                        ability,
                        Localizer.getInstance().getMessage("lblSelectCountersTypeToRemove") + " (${card.name})",
                        null,
                    )
                }
            counterTable.put(null, card, kind, 1)
            if (left.merge(kind, -1, Int::plus) == 0) left.remove(kind)
        }
    }
}

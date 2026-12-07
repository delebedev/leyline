package leyline.game.mapping

import forge.card.mana.ManaCost
import forge.game.spellability.SpellAbility
import leyline.bridge.ActionManaCosts
import leyline.bridge.getPlayableManaAbilities
import leyline.bridge.types.ManaColorMapping
import leyline.game.state.AbilityRegistry
import wotc.mtgo.gre.external.messaging.Messages.AutoTapAction
import wotc.mtgo.gre.external.messaging.Messages.AutoTapSolution
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ManaInfo
import wotc.mtgo.gre.external.messaging.Messages.ManaPaymentOption
import wotc.mtgo.gre.external.messaging.Messages.ManaSpecType
import forge.game.zone.ZoneType as ForgeZoneType

/**
 * Builds predictive auto-tap suggestions for payable action costs.
 *
 * Preserve the client-visible mana details here: predictive ids start at 10,
 * snow sources carry `FromSnow`, mana ability ids match the tapped source, and
 * two-generic hybrid costs may be paid either by color or by two generic mana,
 * and two-colour hybrid costs by either of their colours. A Phyrexian symbol is
 * planned with mana of one of its colours while a source is left for it and is
 * otherwise left to life. One activation gives the plan [ManaSource.amount] mana
 * of its one colour, so a source such as Gilded Lotus can pay several symbols; its
 * auto-tap action states everything the activation makes. An activation that
 * costs mana counts only the mana it makes beyond that cost. An unchosen X is left
 * out, so a plan pays the rest of the cost and the smallest legal X.
 */
internal object ActionAutoTapSupport {
    private const val INITIAL_MANA_ID = 10

    /** One way to activate a source: the mana ability, its colour, and the mana one activation gives the plan and makes. */
    internal data class ManaSource(
        val instanceId: Int,
        val color: ManaColor,
        val abilityGrpId: Int,
        val fromSnow: Boolean,
        /** The mana one activation gives the plan to spend: what it makes less any mana its activation costs, and at least one. */
        val amount: Int = 1,
        /** All the mana one activation makes; above [amount] when the activation itself costs mana. */
        val produced: Int = amount,
    )

    /**
     * The cost a plan for [ability] must cover: [cost] with each X at its smallest legal value.
     * An X that may be 0 adds nothing; "X can't be 0" adds one generic mana per X
     * ([ActionManaCosts.minimumX]).
     */
    fun planningCost(
        cost: ManaCost,
        ability: SpellAbility,
    ): ManaCost {
        val xMin = ActionManaCosts.minimumX(ability)
        val xCount = cost.countX()
        return if (xMin > 0 && xCount > 0) ManaCost.combine(cost, ManaCost.get(xMin * xCount)) else cost
    }

    fun build(
        manaCost: ManaCost,
        context: ActionBuildContext,
    ): AutoTapSolution? =
        // A cost that needs no source, such as {X} or Phyrexian symbols left to life, has no solution.
        planPayment(manaCost, collectManaSources(context))?.takeIf { it.isNotEmpty() }?.let(::buildAutoTapSolution)

    /** What may pay one symbol instead of mana of its colours. */
    private enum class Alternative { None, TwoGeneric, Life }

    /** One coloured, hybrid or Phyrexian symbol: the colours that may pay it, and what may pay it instead. */
    private data class SymbolRequirement(
        val colors: List<ManaColor>,
        val alternative: Alternative,
    )

    private fun symbolRequirements(manaCost: ManaCost): List<SymbolRequirement> {
        val colored = mutableListOf<SymbolRequirement>()
        val flexible = mutableListOf<SymbolRequirement>()
        for (shard in manaCost) {
            val orTwoGenericColor = ManaColorMapping.fromOrTwoGenericShard(shard)
            if (orTwoGenericColor != null) {
                flexible.add(SymbolRequirement(listOf(orTwoGenericColor), Alternative.TwoGeneric))
                continue
            }
            val phyrexianColors = ManaColorMapping.fromPhyrexianShard(shard)?.filter { it != ManaColor.Phyrexian_afc9 }
            if (phyrexianColors != null) {
                flexible.add(SymbolRequirement(phyrexianColors, Alternative.Life))
                continue
            }
            // An X still in the cost is chosen during payment; zero needs no source.
            val colors =
                ManaColorMapping.fromTwoColorHybridShard(shard)
                    ?: ManaColorMapping.fromShard(shard)?.takeIf { it != ManaColor.X }?.let(::listOf)
                    ?: continue
            colored.add(SymbolRequirement(colors, Alternative.None))
        }
        return colored + flexible
    }

    /**
     * Chooses one activation per source card for [manaCost], or returns null when [sources] cannot pay it.
     *
     * Coloured, hybrid and Phyrexian symbols are searched; generic mana is then taken from what the chosen
     * activations have left, then from unused cards. A symbol is paid from an activation already chosen
     * before a new card is tapped. The search runs over distinct cards, never over a card's per-colour
     * entries, takes new cards in increasing order for identical consecutive symbols, and gives up at once
     * when the mana still available is less than the unpaid symbols only mana can pay, such as coloured
     * symbols but not Phyrexian ones, plus the generic mana still unpaid.
     */
    internal fun planPayment(
        manaCost: ManaCost,
        sources: List<ManaSource>,
    ): List<ManaSource>? {
        val requirements = symbolRequirements(manaCost)
        val cards = sources.groupBy { it.instanceId }.values.map { entries -> entries.sortedByDescending { it.amount } }
        return PaymentSearch(requirements, cards, manaCost.genericCost).run()
    }

    private class PaymentSearch(
        private val requirements: List<SymbolRequirement>,
        private val cards: List<List<ManaSource>>,
        private val generic: Int,
    ) {
        private val activation = arrayOfNulls<ManaSource>(cards.size)
        private val left = IntArray(cards.size)
        private val chosen = IntArray(requirements.size) { -1 }
        private val tapped = mutableListOf<Int>()
        private val mostMana = IntArray(cards.size) { i -> cards[i].first().amount }

        /** Mana still obtainable: what chosen activations have left plus the most each unused card can make. */
        private var available = mostMana.sum()

        /** Symbols from each index on that only mana can pay. */
        private val manaOnly =
            IntArray(requirements.size + 1).also { counts ->
                for (i in requirements.indices.reversed()) {
                    counts[i] = counts[i + 1] + if (requirements[i].alternative == Alternative.Life) 0 else 1
                }
            }

        fun run(): List<ManaSource>? = if (assign(0, 0)) tapped.map { checkNotNull(activation[it]) } else null

        private fun assign(
            index: Int,
            extraGeneric: Int,
        ): Boolean {
            if (available < manaOnly[index] + generic + extraGeneric) return false
            if (index == requirements.size) return payGeneric(generic + extraGeneric)
            val requirement = requirements[index]
            for (i in cards.indices) {
                val current = activation[i] ?: continue
                if (left[i] == 0 || !requirement.colors.any { canPayRequirement(current, it) }) continue
                spend(i)
                chosen[index] = -1
                if (assign(index + 1, extraGeneric)) return true
                unspend(i)
            }
            val firstCard = if (index > 0 && requirements[index - 1] == requirement) chosen[index - 1] + 1 else 0
            for (i in firstCard until cards.size) {
                if (activation[i] != null) continue
                for (entry in cards[i]) {
                    if (!requirement.colors.any { canPayRequirement(entry, it) }) continue
                    take(i, entry)
                    chosen[index] = i
                    if (assign(index + 1, extraGeneric)) return true
                    release(i)
                }
            }
            chosen[index] = -1
            return when (requirement.alternative) {
                Alternative.None -> false
                // A two-generic hybrid may instead be paid with two generic mana.
                Alternative.TwoGeneric -> assign(index + 1, extraGeneric + 2)
                // A Phyrexian symbol left without mana is paid with 2 life.
                Alternative.Life -> assign(index + 1, extraGeneric)
            }
        }

        /** Leftover mana first, then new cards at their largest activation; [assign] ensured enough remains. */
        private fun payGeneric(needed: Int): Boolean {
            var remaining = needed
            for (i in cards.indices) {
                while (remaining > 0 && activation[i] != null && left[i] > 0) {
                    spend(i)
                    remaining--
                }
            }
            for (i in cards.indices) {
                if (remaining <= 0) break
                if (activation[i] != null) continue
                take(i, cards[i].first())
                remaining--
                while (remaining > 0 && left[i] > 0) {
                    spend(i)
                    remaining--
                }
            }
            check(remaining <= 0) { "generic mana exceeded the available mana the search checked" }
            return true
        }

        private fun spend(card: Int) {
            left[card]--
            available--
        }

        private fun unspend(card: Int) {
            left[card]++
            available++
        }

        private fun take(
            card: Int,
            entry: ManaSource,
        ) {
            activation[card] = entry
            left[card] = entry.amount - 1
            available += left[card] - mostMana[card]
            tapped.add(card)
        }

        private fun release(card: Int) {
            tapped.removeAt(tapped.lastIndex)
            available += mostMana[card] - left[card]
            left[card] = 0
            activation[card] = null
        }
    }

    private fun canPayRequirement(
        src: ManaSource,
        reqColor: ManaColor,
    ): Boolean =
        if (reqColor == ManaColor.Snow_afc9) {
            src.fromSnow
        } else {
            reqColor == ManaColor.Generic || src.color == ManaColor.Generic || src.color == reqColor
        }

    private fun collectManaSources(context: ActionBuildContext): List<ManaSource> {
        val sources = mutableListOf<ManaSource>()
        for (card in context.player.getZone(ForgeZoneType.Battlefield).cards) {
            if (card.isTapped) continue
            for (sa in getPlayableManaAbilities(card, context.player)) {
                val colors = ActivatedActionEmitter.producedManaColors(sa)
                if (colors.isEmpty()) continue
                val instanceId = context.instanceId(card)
                val abilityGrpId =
                    AbilityRegistry
                        .resolveSpellAbility(
                            sa,
                            { context.cardData(context.grpId(it)) },
                            context::abilityRegistry,
                        )?.abilityGrpId ?: ActivatedActionEmitter.basicLandAbilityGrpId(card, sa)
                // An activation that costs mana, such as Astrolabe's {1}, yields only what it makes beyond that.
                val activationMana =
                    sa.payCosts
                        ?.totalMana
                        ?.takeIf { !it.isNoCost }
                        ?.cmc ?: 0
                val produced = ActivatedActionEmitter.manaPerActivation(sa)
                val amount = (produced - activationMana).coerceAtLeast(1)
                for (color in colors) {
                    sources.add(
                        ManaSource(instanceId, color, abilityGrpId, fromSnow = card.type.isSnow, amount = amount, produced = produced),
                    )
                }
            }
        }
        return sources
    }

    private fun buildAutoTapSolution(activations: List<ManaSource>): AutoTapSolution {
        val builder = AutoTapSolution.newBuilder()
        var manaIdCounter = INITIAL_MANA_ID
        for (src in activations) {
            val manaId = manaIdCounter++
            val manaInfo =
                ManaInfo
                    .newBuilder()
                    .setManaId(manaId)
                    .setColor(src.color)
                    .setSrcInstanceId(src.instanceId)
                    .addSpecs(ManaInfo.Spec.newBuilder().setType(ManaSpecType.Predictive))
                    .setAbilityGrpId(src.abilityGrpId)
                    .setCount(src.produced)
            if (src.fromSnow) {
                manaInfo.addSpecs(ManaInfo.Spec.newBuilder().setType(ManaSpecType.FromSnow))
            }
            builder.addAutoTapActions(
                AutoTapAction
                    .newBuilder()
                    .setInstanceId(src.instanceId)
                    .setAbilityGrpId(src.abilityGrpId)
                    .setManaPaymentOption(
                        ManaPaymentOption.newBuilder().addMana(manaInfo),
                    ),
            )
        }
        return builder.build()
    }
}

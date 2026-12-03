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
 * and two-colour hybrid costs by either of their colours. An unchosen X is left
 * out, so a plan pays the rest of the cost and the smallest legal X.
 */
internal object ActionAutoTapSupport {
    private const val INITIAL_MANA_ID = 10

    internal data class ManaSource(
        val instanceId: Int,
        val color: ManaColor,
        val abilityGrpId: Int,
        val fromSnow: Boolean,
    )

    /**
     * The cost a plan for [ability] must cover: [cost] with each X at its smallest legal value.
     * An X that may be 0 adds nothing; "X can't be 0" adds one generic mana per X.
     */
    fun planningCost(
        cost: ManaCost,
        ability: SpellAbility,
    ): ManaCost {
        val xMin = ability.payCosts?.costMana?.xMin ?: 0
        val xCount = cost.countX()
        return if (xMin > 0 && xCount > 0) ManaCost.combine(cost, ManaCost.get(xMin * xCount)) else cost
    }

    fun build(
        manaCost: ManaCost,
        context: ActionBuildContext,
    ): AutoTapSolution? =
        if (manaCost.any { ManaColorMapping.fromOrTwoGenericShard(it) != null || ManaColorMapping.fromTwoColorHybridShard(it) != null }) {
            buildHybridAutoTapSolution(manaCost, context)
        } else {
            // An X still in the cost is chosen during payment; planningCost adds any minimum X.
            build(ActionManaCosts.forgeManaCostToPairs(manaCost).filter { it.first != ManaColor.X }, context)
        }

    @Suppress("CyclomaticComplexMethod")
    private fun build(
        manaCost: List<Pair<ManaColor, Int>>,
        context: ActionBuildContext,
    ): AutoTapSolution? {
        if (manaCost.isEmpty()) return null
        val sources = collectManaSources(context)

        val usedSourceInstanceIds = mutableSetOf<Int>()
        val matched = mutableListOf<Pair<ManaSource, ManaColor>>()
        val coloredReqs = manaCost.filter { it.first != ManaColor.Generic }
        val genericReqs = manaCost.filter { it.first == ManaColor.Generic }

        for ((reqColor, reqCount) in coloredReqs) {
            var remaining = reqCount
            for (src in sources) {
                if (remaining <= 0) break
                if (src.instanceId in usedSourceInstanceIds) continue
                if (canPayRequirement(src, reqColor)) {
                    usedSourceInstanceIds.add(src.instanceId)
                    matched.add(src to src.color)
                    remaining--
                }
            }
            if (remaining > 0) return null
        }

        for ((_, reqCount) in genericReqs) {
            var remaining = reqCount
            for (src in sources) {
                if (remaining <= 0) break
                if (src.instanceId in usedSourceInstanceIds) continue
                usedSourceInstanceIds.add(src.instanceId)
                matched.add(src to src.color)
                remaining--
            }
            if (remaining > 0) return null
        }

        return buildAutoTapSolution(matched)
    }

    private fun buildHybridAutoTapSolution(
        manaCost: ManaCost,
        context: ActionBuildContext,
    ): AutoTapSolution? = planHybridPayment(manaCost, collectManaSources(context))?.let(::buildAutoTapSolution)

    /** One coloured or hybrid symbol: the colours that may pay it, and whether two generic mana may instead. */
    private data class SymbolRequirement(
        val colors: List<ManaColor>,
        val orTwoGeneric: Boolean,
    )

    private fun symbolRequirements(manaCost: ManaCost): List<SymbolRequirement> {
        val colored = mutableListOf<SymbolRequirement>()
        val orTwoGeneric = mutableListOf<SymbolRequirement>()
        for (shard in manaCost) {
            val orTwoGenericColor = ManaColorMapping.fromOrTwoGenericShard(shard)
            if (orTwoGenericColor != null) {
                orTwoGeneric.add(SymbolRequirement(listOf(orTwoGenericColor), orTwoGeneric = true))
                continue
            }
            // An X still in the cost is chosen during payment; zero needs no source.
            val colors =
                ManaColorMapping.fromTwoColorHybridShard(shard)
                    ?: ManaColorMapping.fromShard(shard)?.takeIf { it != ManaColor.X }?.let(::listOf)
                    ?: continue
            colored.add(SymbolRequirement(colors, orTwoGeneric = false))
        }
        return colored + orTwoGeneric
    }

    /**
     * Assigns whole source cards to a cost with hybrid symbols, or returns null when they cannot pay it.
     *
     * Each card pays one symbol. Only coloured and hybrid symbols are searched; generic mana is then taken
     * from any unused cards. The search runs over distinct cards, never over a card's per-colour entries,
     * takes cards in increasing order for identical consecutive symbols, and gives up at once when too few
     * cards remain for the symbols still unpaid.
     */
    internal fun planHybridPayment(
        manaCost: ManaCost,
        sources: List<ManaSource>,
    ): List<Pair<ManaSource, ManaColor>>? {
        val requirements = symbolRequirements(manaCost)
        val cards = sources.groupBy { it.instanceId }.values.toList()
        if (cards.size < requirements.size + manaCost.genericCost) return null
        return HybridPaymentSearch(requirements, cards, manaCost.genericCost).run()
    }

    private class HybridPaymentSearch(
        private val requirements: List<SymbolRequirement>,
        private val cards: List<List<ManaSource>>,
        private val generic: Int,
    ) {
        private val used = BooleanArray(cards.size)
        private val chosen = IntArray(requirements.size) { -1 }
        private val matched = mutableListOf<Pair<ManaSource, ManaColor>>()
        private var unusedCount = cards.size

        fun run(): List<Pair<ManaSource, ManaColor>>? = if (assign(0, 0)) matched else null

        private fun assign(
            index: Int,
            extraGeneric: Int,
        ): Boolean {
            if (unusedCount < requirements.size - index + generic + extraGeneric) return false
            if (index == requirements.size) return payGeneric(generic + extraGeneric)
            val requirement = requirements[index]
            val firstCard = if (index > 0 && requirements[index - 1] == requirement) chosen[index - 1] + 1 else 0
            for (i in firstCard until cards.size) {
                if (used[i]) continue
                val entry = cards[i].firstOrNull { src -> requirement.colors.any { canPayRequirement(src, it) } } ?: continue
                take(i, entry)
                chosen[index] = i
                if (assign(index + 1, extraGeneric)) return true
                release(i)
            }
            chosen[index] = -1
            // A two-generic hybrid may instead be paid with two generic mana.
            return requirement.orTwoGeneric && assign(index + 1, extraGeneric + 2)
        }

        private fun payGeneric(needed: Int): Boolean {
            var remaining = needed
            for (i in cards.indices) {
                if (remaining == 0) break
                if (used[i]) continue
                cards[i].first().let { take(i, it) }
                remaining--
            }
            return true
        }

        private fun take(
            card: Int,
            entry: ManaSource,
        ) {
            used[card] = true
            unusedCount--
            matched.add(entry to entry.color)
        }

        private fun release(card: Int) {
            matched.removeAt(matched.lastIndex)
            unusedCount++
            used[card] = false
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
                for (color in colors) {
                    sources.add(ManaSource(instanceId, color, abilityGrpId, fromSnow = card.type.isSnow))
                }
            }
        }
        return sources
    }

    private fun buildAutoTapSolution(matched: List<Pair<ManaSource, ManaColor>>): AutoTapSolution {
        val builder = AutoTapSolution.newBuilder()
        var manaIdCounter = INITIAL_MANA_ID
        for ((src, payingColor) in matched) {
            val manaId = manaIdCounter++
            val manaInfo =
                ManaInfo
                    .newBuilder()
                    .setManaId(manaId)
                    .setColor(payingColor)
                    .setSrcInstanceId(src.instanceId)
                    .addSpecs(ManaInfo.Spec.newBuilder().setType(ManaSpecType.Predictive))
                    .setAbilityGrpId(src.abilityGrpId)
                    .setCount(1)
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

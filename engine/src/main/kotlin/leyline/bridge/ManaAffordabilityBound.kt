package leyline.bridge

import forge.card.mana.ManaAtom
import forge.card.mana.ManaCostShard
import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardLists
import forge.game.cost.CostSacrifice
import forge.game.keyword.Keyword
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType

/**
 * Generous upper bound on whether a player could pay an ability's mana cost.
 *
 * Every set of colour requirements is compared with the sources that could pay
 * one of them, and a source may count toward several requirements, except one
 * whose output is all one colour chosen as it is made (Gilded Lotus), which
 * covers only the requirements that one colour pays, and one with a fixed output
 * (a Signet's one white and one black), which covers at most its count of each type. A source adds
 * only the types the ability lets it pay, so mana a spending restriction excludes,
 * such as non-Treasure mana for Security Rhox's alternative cost, adds nothing.
 * A {S} symbol needs mana from a snow source. Sources are
 * floating mana that may pay this ability, mana abilities on the battlefield
 * and in hand (including paid filters and sacrifice outlets), Convoke creatures
 * and Improvise artifacts; a card whose tap both makes mana and pays for the
 * keyword counts once. A card's tap abilities count once, as its best one, and
 * a paid ability counts only when other sources can pay its activation. The
 * total requirement is compared with the net mana those sources add. An announced
 * X is counted before cost reductions, as in payment; an unannounced X counts as
 * its minimum, usually zero. Symbols payable with life count as paid while the
 * player can pay 2 life for each of them; any beyond that need mana of a colour
 * one of them pays.
 *
 * A failed bound proves the cost unaffordable; a passing bound proves nothing.
 */
internal object ManaAffordabilityBound {
    private const val ALL_TYPES = ManaAtom.ALL_MANA_TYPES.toInt()
    private const val ALL_COLOURS = ManaAtom.ALL_MANA_COLORS.toInt()
    private val COLOUR_BITS = ManaAtom.MANATYPES.map { it.toInt() }

    /**
     * [colored] is gross output for colour needs; [net] subtracts activation mana for the total.
     * [oneColour] marks output that is all one colour, chosen as it is made, such as Gilded Lotus's
     * three mana of any one colour: it pays only the requirements that one colour pays.
     * [perType] is a fixed output's count of each type, such as one white and one black for a Signet:
     * it pays at most that many of the requirements each type pays.
     */
    private data class Source(
        val types: Int,
        val colored: Int,
        val net: Int = colored,
        val snow: Boolean = false,
        val oneColour: Boolean = false,
        val perType: Map<Int, Int>? = null,
    )

    fun allows(
        sa: SpellAbility,
        player: Player,
    ): Boolean {
        // An unannounced X counts as its minimum, such as 1 for a suspend whose X can't be 0. It is set
        // on an untracked copy before cost reductions, as payment sets it.
        val minimumX = ActionManaCosts.minimumX(sa)
        val costed =
            if (sa.xManaCostPaid == null && minimumX > 0) {
                sa.copy(sa.hostCard, player, true).also { it.xManaCostPaid = minimumX }
            } else {
                sa
            }
        val cost = ActionManaCosts.computeEffectiveCost(costed, player, expandAnnouncedX = true) ?: return true
        val sources = sources(sa, player)
        var required = cost.genericCost
        val requiredByTypes = mutableMapOf<Int, Int>()
        var lifeShards = 0
        var snowShards = 0
        // Every colour a life-payable symbol could need; which symbols take life is the player's pick.
        val lifeTypes = cost.filter { ActionManaCosts.isLifePayable(it, player) }.fold(0) { acc, shard -> acc or shardTypes(shard) }
        for (shard in cost) {
            when {
                shard == ManaCostShard.X -> Unit
                ActionManaCosts.isLifePayable(shard, player) && player.canPayLife(2 * (lifeShards + 1), false, sa) -> lifeShards++
                // Once life runs out, a remaining symbol needs mana of a colour some life-payable symbol pays.
                ActionManaCosts.isLifePayable(shard, player) -> {
                    required++
                    requiredByTypes.merge(lifeTypes, 1, Int::plus)
                }
                shard.isSnow -> {
                    required++
                    snowShards++
                }
                shard.isGeneric -> required++
                else -> {
                    required++
                    requiredByTypes.merge(shardTypes(shard), 1, Int::plus)
                }
            }
        }
        return required <= sources.sumOf { it.net } &&
            snowShards <= sources.filter { it.snow }.sumOf { it.colored } &&
            coversColours(requiredByTypes, sources)
    }

    /**
     * Every set of colour requirements is covered by the sources that can pay one of them. A source
     * counts its whole output toward the set, except a [Source.oneColour] one, which covers only the
     * requirements its one chosen colour pays, and a [Source.perType] one, which covers at most its count
     * of each type, so a Signet pays one `{B}`, not two. Checking every set, not each requirement alone, keeps
     * Gilded Lotus from paying both `{W}` and `{U}`; a set of single requirements is the per-colour
     * check.
     */
    private fun coversColours(
        requiredByTypes: Map<Int, Int>,
        sources: List<Source>,
    ): Boolean {
        val requirements = requiredByTypes.entries.toList()
        return (1 until (1 shl requirements.size)).all { set ->
            val chosen = requirements.filterIndexed { index, _ -> set and (1 shl index) != 0 }
            chosen.sumOf { it.value } <=
                sources.sumOf { source ->
                    val payable = chosen.filter { source.types and it.key != 0 }
                    when {
                        payable.isEmpty() -> 0
                        // One chosen colour pays every requirement of the set that colour can pay.
                        source.oneColour ->
                            COLOUR_BITS.filter { source.types and it != 0 }.maxOfOrNull { bit ->
                                minOf(source.colored, payable.filter { it.key and bit != 0 }.sumOf { it.value })
                            } ?: 0
                        source.perType != null ->
                            minOf(
                                source.colored,
                                source.perType
                                    .filterKeys { bit -> payable.any { it.key and bit != 0 } }
                                    .values
                                    .sum(),
                            )
                        else -> source.colored
                    }
                }
        }
    }

    private fun shardTypes(shard: ManaCostShard): Int = shard.colorMask.toInt() or (if (shard.isColorless) ManaAtom.COLORLESS else 0)

    private fun sources(
        sa: SpellAbility,
        player: Player,
    ): List<Source> =
        buildList {
            var floating = 0
            for (mana in player.manaPool) {
                floating++
                val types = payableTypes(sa, mana.sourceCard, mana.color.toInt().takeIf { it != 0 } ?: ManaAtom.COLORLESS)
                if (types != 0 && mana.meetsManaRestrictions(sa)) add(Source(types, 1, snow = mana.isSnow))
            }
            // A spell's own card leaves the hand when cast, so its hand mana abilities cannot pay for it.
            val hand = player.getCardsIn(ZoneType.Hand).filter { !(sa.isSpell && it == sa.hostCard) }
            val options = (player.getCardsIn(ZoneType.Battlefield) + hand).flatMap { manaAbilityOptions(it, sa, player) }
            val units = usableUnits(options, floating).toMutableMap()
            val host = sa.hostCard
            val untapped = player.getCardsIn(ZoneType.Battlefield).filter { !it.isTapped }
            val convoke = host?.hasKeyword(Keyword.CONVOKE) == true
            val improvise = host?.hasKeyword(Keyword.IMPROVISE) == true
            for (card in untapped) {
                val tapTypes =
                    when {
                        convoke && card.isCreature -> card.color.color.toInt()
                        improvise && card.isArtifact -> 0
                        else -> continue
                    }
                // One tap pays either as mana or for the keyword, so a card that is also a mana
                // source counts once, as the better of the two.
                units.merge(card, Source(tapTypes, 1)) { mana, tap ->
                    mana.copy(types = mana.types or tap.types, colored = maxOf(mana.colored, 1), net = maxOf(mana.net, 1), perType = null)
                }
            }
            addAll(units.values)
        }

    /**
     * One way to use a mana ability. [unit] groups abilities that exclude each other:
     * every tap ability of a card shares the card's single untap, while other abilities
     * stand alone. [source] is what it adds toward this payment; [gross] is all the mana
     * it adds, which may pay another ability's activation even when restricted here.
     */
    private data class Option(
        val unit: Any,
        val source: Source,
        val gross: Int,
        val activationMana: Int,
    )

    /**
     * A paid ability, such as a filter, counts only when mana from other units, floating
     * mana included, can cover its activation; the check repeats so filters may feed each
     * other. Each unit then contributes its best usable option once.
     */
    private fun usableUnits(
        options: List<Option>,
        floating: Int,
    ): Map<Any, Source> {
        val byUnit = options.groupBy { it.unit }
        val usable = options.filter { it.activationMana == 0 }.toMutableSet()

        fun gross(unit: Any): Int = byUnit.getValue(unit).filter { it in usable }.maxOfOrNull { it.gross } ?: 0
        do {
            val added =
                options.filter { option ->
                    option !in usable &&
                        floating + byUnit.keys.filter { it != option.unit }.sumOf(::gross) >= option.activationMana
                }
            usable += added
        } while (added.isNotEmpty())
        return byUnit
            .mapNotNull { (unit, unitOptions) ->
                // Mana this payment cannot spend adds no colour, though it may pay an activation.
                val live = unitOptions.filter { it in usable && it.source.colored > 0 }.map { it.source }
                if (live.isEmpty()) return@mapNotNull null
                unit to
                    Source(
                        live.fold(0) { acc, source -> acc or source.types },
                        live.maxOf { it.colored },
                        live.maxOf { it.net },
                        live.any { it.snow },
                        live.all { it.oneColour },
                        // Per type, the most any one option makes; unbounded when any option is.
                        live
                            .map { it.perType }
                            .takeIf { types -> types.all { it != null } }
                            ?.fold(emptyMap<Int, Int>()) { acc, types ->
                                (acc.keys + types!!.keys).associateWith {
                                    maxOf(
                                        acc[it] ?: 0,
                                        types[it] ?: 0,
                                    )
                                }
                            },
                    )
            }.toMap()
    }

    private fun manaAbilityOptions(
        card: Card,
        paying: SpellAbility,
        player: Player,
    ): List<Option> =
        getPlayableManaAbilities(card, player).mapNotNull { ability ->
            val mana = ability.manaPart ?: return@mapNotNull null
            val cost = ability.payCosts
            if (card.isTapped && cost?.hasTapCost() == true) return@mapNotNull null
            val produced = if (mana.isComboMana) mana.getComboColors(ability) else mana.origProduced
            val types =
                when {
                    ability.api == ApiType.ManaReflected -> ALL_TYPES
                    // Mana of any colour, or of a chosen colour, is never colourless.
                    mana.isAnyMana || "Chosen" in produced -> ALL_COLOURS
                    else ->
                        produced.split(" ").fold(0) { acc, token -> acc or ManaAtom.fromName(token).toInt() }.takeIf { it != 0 }
                            ?: ALL_TYPES
                }
            val perActivation =
                (if (mana.isComboMana || mana.isAnyMana) 1 else produced.split(" ").count { it.isNotBlank() }) *
                    AbilityUtils.calculateAmount(card, ability.getParamOrDefault("Amount", "1"), ability)
            val activationMana = cost?.totalMana?.cmc ?: 0
            val count = activations(card, ability, player)
            val gross = perActivation.coerceAtLeast(1) * count
            val payable = payableTypes(paying, card, types)
            val perType =
                ActionManaCosts
                    .fixedManaTokens(ability)
                    ?.groupingBy { ManaAtom.fromName(it).toInt() and payable }
                    ?.eachCount()
                    ?.filterKeys { it != 0 }
                    ?.mapValues { it.value * count }
            val source =
                if (payable != 0 && mana.meetsManaRestrictions(paying)) {
                    Source(
                        payable,
                        colored = gross,
                        net = (perActivation - activationMana).coerceAtLeast(0) * count,
                        snow = card.isSnow,
                        // Several mana of one colour chosen as it is made; a combination may mix colours.
                        oneColour = count == 1 && !mana.isComboMana && (mana.isAnyMana || "Chosen" in produced),
                        perType = perType,
                    )
                } else {
                    Source(0, colored = 0, net = 0)
                }
            // A card untaps once, so its tap abilities exclude each other.
            val unit: Any = if (cost?.hasTapCost() == true) card else ability
            Option(
                unit = unit,
                source = source,
                gross = gross,
                activationMana = activationMana,
            )
        }

    /** The [types] of mana from [source] that [paying]'s spending restrictions let it spend. */
    private fun payableTypes(
        paying: SpellAbility,
        source: Card,
        types: Int,
    ): Int =
        ManaAtom.MANATYPES.fold(0) { acc, type ->
            if (types and type.toInt() != 0 && paying.allowsPayingWithShard(source, type)) acc or type.toInt() else acc
        }

    /** Untapped repeatable sacrifice outlets may activate once per permanent they can sacrifice. */
    private fun activations(
        card: Card,
        ability: SpellAbility,
        player: Player,
    ): Int {
        val cost = ability.payCosts ?: return 1
        if (cost.hasTapCost()) return 1
        val sacrifice = cost.costParts.filterIsInstance<CostSacrifice>().singleOrNull() ?: return 1
        if (sacrifice.payCostFromSource()) return 1
        return CardLists.getValidCards(player.getCardsIn(ZoneType.Battlefield), sacrifice.type, player, card, ability).size
    }
}

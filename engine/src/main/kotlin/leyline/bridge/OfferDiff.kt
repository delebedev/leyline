package leyline.bridge

import forge.ai.ComputerUtilAbility
import forge.card.CardStateName
import forge.card.mana.ManaCost
import forge.card.mana.ManaCostShard
import forge.game.Game
import forge.game.GameActionUtil
import forge.game.card.Card
import forge.game.cost.CostPartMana
import forge.game.player.Player
import forge.game.spellability.LandAbility
import forge.game.spellability.OptionalCost
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import leyline.bridge.handoff.GameActionBridge.ActionOffer
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.types.ForgeCardId
import wotc.mtgo.gre.external.messaging.Messages.ActionType

/**
 * Compares one published priority window with Forge's own enumeration of what
 * the priority player can play.
 *
 * - **F**: `Card.getAllPossibleAbilities(player, true)` over the cards Forge AI
 *   considers for that player ([ComputerUtilAbility.getAvailableCards]), plus
 *   every graveyard and command zone, and opposing hands where Forge grants play permission.
 * - **C**: Leyline's [PriorityActionCandidates] for the window.
 * - **O**: the published offers. Active offers map back to Forge abilities
 *   through [ActionOffer.command]; inactive Casts match the signature bound to
 *   their published action. Other inactive actions match by card and [Kind],
 *   each standing for at most one F ability. An F
 *   ability counts as offered inactive only
 *   when Leyline's own availability check rejects it; otherwise the inactive
 *   action belongs to another ability and this one was dropped. Candidate
 *   abilities claim inactive actions before the rest of F, so an ability
 *   Leyline never built cannot take the inactive action of one it did.
 * - **A**: the projection's [OfferAccounting.Result], when it accounted for
 *   its candidates. A dropped candidate suppressed under a named
 *   [OfferSuppression] is named; a candidate it did not account for and that
 *   no other bucket reports is [OfferDiffBucket.Unaccounted].
 *
 * Abilities match by [signature], since Forge builds a fresh copy of every
 * alternative-cost ability on each enumeration. An F ability whose exact
 * signature is not offered still counts as offered when it cannot be cast on
 * its own ([needsVariant]) and an active offer is one of its cost variants
 * ([isCostVariant]): Leyline offers required additional-cost choices and
 * Jumpstart or Retrace payments as separate actions of the one Forge spell.
 * Abilities have no such split, so two abilities of one card never stand in
 * for each other.
 *
 * Every difference falls into one [OfferDiffBucket] and is named by the first
 * [OfferDiffRule] that matches it; a difference no rule names is a gap.
 */
object OfferDiff {
    enum class Kind { Spell, Land, Ability, Mana }

    /** One inactive action, by exact [signature] when bound, or by card, [Kind] and land face. */
    data class InactiveOffer(
        val cardId: Int,
        val kind: Kind,
        val backFace: Boolean = false,
        val signature: String? = null,
    )

    fun compare(
        game: Game,
        player: Player,
        candidates: PriorityActionCandidates,
        offers: List<ActionOffer>,
        inactive: List<InactiveOffer>,
        accounting: OfferAccounting.Result? = null,
    ): List<OfferDiffEntry> =
        NonInteractiveScope.bestEffort {
            val forge = forgeEnumeration(game, player)
            classify(
                diff(
                    forge,
                    candidateAbilities(candidates),
                    offers,
                    inactive,
                    canExecute = { ActionAvailability.canExecute(it, player) },
                    accounting = accounting,
                    landCard = { id -> findCard(game, ForgeCardId(id)) },
                ),
            )
        }

    /** F: what Forge lists as playable by [player] from every card it could play from. */
    fun forgeEnumeration(
        game: Game,
        player: Player,
    ): List<SpellAbility> {
        val permittedHands =
            game.players
                .filter { it != player }
                .flatMap { it.getCardsIn(ZoneType.Hand) }
                .filter { card -> card.mayPlay(player).any { it.grantsZonePermissions() } }
        val cards =
            (
                ComputerUtilAbility.getAvailableCards(game, player) +
                    game.getCardsIn(listOf(ZoneType.Graveyard, ZoneType.Exile, ZoneType.Command)) +
                    permittedHands
            ).distinctBy { it.id }
        return cards.flatMap { it.getAllPossibleAbilities(player, true) }
    }

    private fun candidateAbilities(candidates: PriorityActionCandidates): List<SpellAbility> =
        candidates.all.flatMap { candidate ->
            candidate.casts + candidate.activations + candidate.manaAbilities +
                listOfNotNull(candidate.landAbility, candidate.mdfcLandAbility)
        }

    @Suppress("LongMethod", "CyclomaticComplexMethod") // one pass per bucket over the same indexes.
    internal fun diff(
        forge: List<SpellAbility>,
        candidates: List<SpellAbility>,
        offers: List<ActionOffer>,
        inactive: Collection<InactiveOffer>,
        canExecute: (SpellAbility) -> Boolean,
        accounting: OfferAccounting.Result? = null,
        landCard: (Int) -> Card? = { null },
    ): List<OfferDiffEntry> {
        val offered = offers.mapNotNull { offeredAbility(it.command) }
        // A land play names only its card; the action type says which face it plays.
        val offeredLands =
            offers.mapNotNullTo(mutableSetOf()) { offer ->
                (offer.command as? PlayerAction.PlayLand)?.let { it.cardId.value to (offer.action.actionType == ActionType.PlayMdfc) }
            }
        val offeredSignatures = offered.mapTo(mutableSetOf()) { signature(it) }
        val offeredByFamily = offered.groupBy { family(it) }
        val candidateSignatures = candidates.mapTo(mutableSetOf()) { signature(it) }
        val candidatesByFamily = candidates.groupBy { family(it) }
        val forgeSignatures = forge.mapTo(mutableSetOf()) { signature(it) }
        val forgeByFamily = forge.groupBy { family(it) }

        fun hasVariant(
            base: SpellAbility,
            byFamily: Map<String, List<SpellAbility>>,
        ) = byFamily[family(base)].orEmpty().any { isCostVariant(it, base) }

        fun isCandidate(sa: SpellAbility) = signature(sa) in candidateSignatures || hasVariant(sa, candidatesByFamily)

        // A spell with required additional costs is played through Forge's variants of it, so those decide it.
        fun isExecutable(sa: SpellAbility): Boolean = GameActionUtil.getAdditionalCostSpell(sa).any(canExecute)

        val boundInactiveByFamily =
            accounting
                ?.inactiveCasts
                .orEmpty()
                .values
                .groupBy { family(it) }

        fun inactiveKeys(sa: SpellAbility): List<InactiveOffer> {
            val kind = kindOf(sa)
            val key = InactiveOffer(sa.hostCard.id, kind, kind == Kind.Land && isBackFace(sa))
            val bound = boundInactiveByFamily[family(sa)].orEmpty()
            if (bound.isEmpty()) return listOf(key)
            val exact = signature(sa)
            if (bound.any { signature(it) == exact }) return listOf(key.copy(signature = exact))
            if (!needsVariant(sa)) return listOf(key)
            return bound
                .filter { isCostVariant(it, sa) }
                .map { key.copy(signature = signature(it)) }
                .ifEmpty { listOf(key) }
        }
        val forgeOccurrences = forge.groupBy(::signature)
        val offeredOccurrences = offered.groupBy(::signature)
        val distinctBindings = offeredOccurrences.mapValues { (_, copies) -> copies.distinctBy { it.id }.size }
        val unoffered =
            forgeOccurrences.flatMap { (key, occurrences) ->
                val sa = occurrences.first()
                when {
                    sa.countsOccurrences() -> occurrences.distinctBy { it.id }.drop(distinctBindings[key] ?: 0)
                    key in offeredSignatures -> emptyList()
                    needsVariant(sa) && hasVariant(sa, offeredByFamily) -> emptyList()
                    kindOf(sa) == Kind.Land && (sa.hostCard.id to isBackFace(sa)) in offeredLands -> emptyList()
                    else -> listOf(sa)
                }
            }
        val candidateOccurrences = candidates.distinctBy { signature(it) to it.id }.groupingBy(::signature).eachCount()
        val missingIndex = mutableMapOf<String, Int>()
        val (built, notBuilt) =
            unoffered.partition { sa ->
                if (!sa.countsOccurrences()) return@partition isCandidate(sa)
                val key = signature(sa)
                val observed = missingIndex.getOrDefault(key, 0) + 1
                missingIndex[key] = observed
                observed + distinctBindings.getOrDefault(key, 0) <= candidateOccurrences.getOrDefault(key, 0)
            }
        val builtMissing =
            java.util.Collections
                .newSetFromMap(java.util.IdentityHashMap<SpellAbility, Boolean>())
                .apply { addAll(built) }
        // Each inactive action stands for at most one F ability; candidates claim first.
        val unclaimedInactive = inactive.groupingBy { it }.eachCount().toMutableMap()
        val claimed = java.util.IdentityHashMap<SpellAbility, InactiveOffer>()
        for (sa in built + notBuilt) {
            val key = inactiveKeys(sa).firstOrNull { (unclaimedInactive[it] ?: 0) > 0 } ?: continue
            if (isExecutable(sa)) continue
            unclaimedInactive[key] = unclaimedInactive.getValue(key) - 1
            claimed[sa] = key
        }
        val shown = claimed.values.mapTo(mutableSetOf()) { it.copy(backFace = false) }
        val suppressions = accounting?.suppressed.orEmpty().associate { (sa, rule) -> signature(sa) to rule }
        val unaccountedBySignature = accounting?.unaccounted.orEmpty().associate { (sa, outcome) -> signature(sa) to outcome }

        val missing =
            unoffered.map { sa ->
                val key = signature(sa)
                val bucket =
                    when {
                        sa in claimed -> OfferDiffBucket.OfferedInactive
                        sa in builtMissing -> OfferDiffBucket.ProjectionDrop
                        else -> OfferDiffBucket.EnumerationGap
                    }
                // Forge listing a play it would reject now is a contradiction, so that drop stays unnamed.
                entry(
                    bucket,
                    sa,
                    costVariant = false,
                    unaffordable = bucket == OfferDiffBucket.ProjectionDrop && !isExecutable(sa),
                    inactiveShown = inactiveKeys(sa).any { it.copy(backFace = false) in shown },
                    suppression =
                        suppressions[key]?.takeIf {
                            bucket == OfferDiffBucket.ProjectionDrop &&
                                it != OfferSuppression.NotPlayableNow &&
                                key !in unaccountedBySignature
                        },
                    hint = unaccountedBySignature[key]?.hint,
                )
            }
        val extra =
            offeredOccurrences
                .flatMap { (key, occurrences) ->
                    if (occurrences.first().countsOccurrences()) {
                        occurrences.drop(forgeOccurrences[key].orEmpty().distinctBy { it.id }.size)
                    } else if (key in forgeSignatures) {
                        emptyList()
                    } else {
                        occurrences.take(1)
                    }
                }.map { sa ->
                    entry(
                        OfferDiffBucket.OfferedNotInForge,
                        sa,
                        costVariant = forgeByFamily[family(sa)].orEmpty().any { isCostVariant(sa, it) },
                    )
                }
        val forgeLands = forge.filter { it.isLandAbility }.mapTo(mutableSetOf()) { it.hostCard.id to isBackFace(it) }
        val extraLands =
            offeredLands.filterNot { it in forgeLands }.mapNotNull { face ->
                val land =
                    candidates.firstOrNull { it.isLandAbility && it.hostCard.id == face.first && isBackFace(it) == face.second }
                        ?: landCard(face.first)?.let { landPlay(it, backFace = face.second) }
                        ?: return@mapNotNull null
                entry(OfferDiffBucket.OfferedNotInForge, land, costVariant = false)
            }
        val reported = unoffered.mapTo(mutableSetOf()) { signature(it) }
        val unaccounted =
            accounting
                ?.unaccounted
                .orEmpty()
                .filter { (sa, _) -> signature(sa) !in offeredSignatures && signature(sa) !in reported }
                .distinctBy { (sa, _) -> signature(sa) }
                .map { (sa, outcome) -> entry(OfferDiffBucket.Unaccounted, sa, costVariant = false, hint = outcome.hint) }
        return missing + extra + extraLands + unaccounted
    }

    /** A land play of [card]'s front face, or of its modal double-faced back face. */
    private fun landPlay(
        card: Card,
        backFace: Boolean,
    ): SpellAbility? =
        if (backFace) {
            buildMdfcBackLandAbility(card)
        } else {
            LandAbility(card, card.getState(CardStateName.Original) ?: card.currentState)
        }

    /**
     * [base] cannot be cast without adding a cost to it: its card requires one of several additional costs, or it
     * is a graveyard cast that Jumpstart or Retrace allows. Only then does an offered cost variant stand for it.
     */
    internal fun needsVariant(base: SpellAbility): Boolean {
        if (!base.isSpell) return false
        val card = base.hostCard ?: return false
        if (card.keywords.any { it.original.startsWith("AlternateAdditionalCost") }) return true
        return card.isInZone(ZoneType.Graveyard) &&
            base.alternativeCost == null &&
            base.mayPlay == null &&
            GameActionUtil.getOptionalCostValues(base).any { it.type == OptionalCost.Jumpstart || it.type == OptionalCost.Retrace }
    }

    /** A land play of a modal double-faced card's back face. */
    private fun isBackFace(sa: SpellAbility): Boolean = sa.cardState?.stateName == CardStateName.Backside

    internal fun classify(entries: List<OfferDiffEntry>): List<OfferDiffEntry> =
        entries.map { entry -> entry.copy(rule = OfferDiffRule.entries.firstOrNull { it.matches(entry) }) }

    private fun offeredAbility(command: PlayerAction): SpellAbility? =
        (command as? PlayerAction.CastSpell)?.ability
            ?: (command as? PlayerAction.ActivateAbility)?.ability
            ?: (command as? PlayerAction.ActivateMana)?.ability

    fun kindOf(sa: SpellAbility): Kind =
        when {
            sa.isLandAbility -> Kind.Land
            sa.isManaAbility() -> Kind.Mana
            sa.isSpell -> Kind.Spell
            else -> Kind.Ability
        }

    private fun SpellAbility.countsOccurrences(): Boolean = !isSpell && !isLandAbility

    /** Identity of one playable ability that survives Forge rebuilding its alternative-cost copies. */
    internal fun signature(sa: SpellAbility): String =
        listOf(
            family(sa),
            // Forge's spell text omits mana. Two flashback abilities can differ only in price.
            sa.payCosts?.let { if (sa.isSpell) it.toSimpleString() else it.toString() }.orEmpty(),
            sa.optionalCosts
                .map { it.name }
                .sorted()
                .joinToString("+"),
            sa.description.orEmpty(),
        ).joinToString("|")

    /**
     * [variant] is the spell [base] with costs added: an additional-cost choice or a Jumpstart
     * or Retrace payment. It shares [base]'s [family] and pays everything [base]
     * pays. A cost that replaces the mana cost, such as one granted by a static
     * ability, is a different play.
     */
    internal fun isCostVariant(
        variant: SpellAbility,
        base: SpellAbility,
    ): Boolean {
        if (kindOf(variant) != Kind.Spell || family(variant) != family(base) || signature(variant) == signature(base)) return false
        val variantCost = variant.payCosts ?: return false
        val baseCost = base.payCosts ?: return true
        val variantParts = variantCost.costParts.filterNot { it is CostPartMana }.map { it.toString() }
        val baseParts = baseCost.costParts.filterNot { it is CostPartMana }.map { it.toString() }
        return variantParts.containsAll(baseParts) && manaCovers(variantCost.totalMana, baseCost.totalMana)
    }

    private fun manaCovers(
        cost: ManaCost,
        base: ManaCost,
    ): Boolean {
        val shards = cost.groupingBy { it }.eachCount()
        val coloured = base.filter { it != ManaCostShard.GENERIC }.groupingBy { it }.eachCount()
        return cost.cmc >= base.cmc && coloured.all { (shard, count) -> (shards[shard] ?: 0) >= count }
    }

    /** [signature] without the cost: the one Forge ability every cost variant of it shares. */
    internal fun family(sa: SpellAbility): String =
        listOf(
            sa.hostCard?.id ?: -1,
            kindOf(sa).name,
            sa.cardState
                ?.stateName
                ?.name
                .orEmpty(),
            sa.api?.name.orEmpty(),
            sa.alternativeCost?.name.orEmpty(),
            sa.mayPlay?.id ?: -1,
            sa.isCastFaceDown,
        ).joinToString("|")

    @Suppress("LongParameterList") // one constructor of the entry per bucket's facts.
    private fun entry(
        bucket: OfferDiffBucket,
        sa: SpellAbility,
        costVariant: Boolean,
        unaffordable: Boolean = false,
        inactiveShown: Boolean = false,
        suppression: OfferSuppression? = null,
        hint: String? = null,
    ): OfferDiffEntry {
        val card: Card = sa.hostCard
        return OfferDiffEntry(
            bucket = bucket,
            card = card.name,
            zone = card.zone?.zoneType?.name ?: "None",
            kind = kindOf(sa),
            apiType = sa.api?.name ?: kindOf(sa).name,
            ability = describe(sa),
            description = sa.description.orEmpty(),
            alternativeCost = sa.alternativeCost?.name,
            optionalCosts = sa.optionalCosts.map { it.name }.sorted(),
            keywordAbility = sa.keyword?.keyword?.name,
            costVariant = costVariant,
            unaffordable = unaffordable,
            castFaceDown = sa.isCastFaceDown,
            turnFaceUp = sa.isTurnFaceUp,
            illegalOnStack = sa.isSpell && !passesCastStartChecks(sa),
            noPayableAdditionalCost = bucket == OfferDiffBucket.EnumerationGap && hasNoPayableAdditionalCost(sa),
            sample = sample(card),
            inactiveShown = inactiveShown,
            suppression = suppression,
            hint = hint,
        )
    }

    /**
     * A spell that requires one of several additional costs, none of which can be
     * paid now. Forge lists the spell itself; casting it would fail at payment.
     * Building the variants allocates ability copies, so this runs only for gaps.
     */
    private fun hasNoPayableAdditionalCost(sa: SpellAbility): Boolean =
        sa.isSpell &&
            sa.hostCard.keywords.any { it.original.startsWith("AlternateAdditionalCost") } &&
            GameActionUtil.getAdditionalCostSpell(sa).isEmpty()

    /** The window and card state the difference appeared in, for triage. */
    private fun sample(card: Card): String {
        val game = card.game
        val flags =
            listOfNotNull(
                "tapped".takeIf { card.isTapped },
                "entered-this-turn".takeIf { card.enteredThisTurn() },
                "face-down".takeIf { card.isFaceDown },
            )
        return "turn=${game.phaseHandler.turn} phase=${game.phaseHandler.phase} stack=${game.stack.size()}" +
            flags.joinToString("") { " $it" }
    }

    private fun describe(sa: SpellAbility): String {
        val cost = sa.payCosts?.toSimpleString().orEmpty()
        val variant = sa.alternativeCost?.name ?: sa.optionalCosts.joinToString("+") { it.name }.ifEmpty { null }
        return listOfNotNull(kindOf(sa).name, variant, cost.ifEmpty { null }).joinToString(" ")
    }
}

/**
 * Where an F ability and the published window disagree.
 *
 * [EnumerationGap] and [ProjectionDrop] are both plays Forge lists and the
 * player is not offered; they differ by the stage that lost the play.
 */
enum class OfferDiffBucket {
    /** In F, not a Leyline candidate. */
    EnumerationGap,

    /** In F and a candidate, but neither an active nor an inactive offer. */
    ProjectionDrop,

    /** In F and offered only as an inactive action. */
    OfferedInactive,

    /** Offered as an active action, not in F: an intended split or an over-offer. */
    OfferedNotInForge,

    /** A candidate the projection neither offered, showed inactive, nor suppressed under a named rule. */
    Unaccounted,
}

/** One ability on which F and the published window disagree, with the rule that names it. */
data class OfferDiffEntry(
    val bucket: OfferDiffBucket,
    val card: String,
    val zone: String,
    val kind: OfferDiff.Kind,
    val apiType: String,
    val ability: String,
    /** Forge's text for the ability, which tells apart abilities whose kind and cost read the same. */
    val description: String = "",
    val alternativeCost: String? = null,
    val optionalCosts: List<String> = emptyList(),
    val keywordAbility: String? = null,
    /** An offered ability that shares its Forge ability with an F entry and differs only in cost. */
    val costVariant: Boolean = false,
    /** A dropped play that Leyline's availability check rejects: the player could not have made it. */
    val unaffordable: Boolean = false,
    val castFaceDown: Boolean = false,
    val turnFaceUp: Boolean = false,
    /**
     * A spell that would fail a check Forge makes only once the cast has started: a cast permission
     * valid only for some stack state, or a can't-be-cast restriction.
     */
    val illegalOnStack: Boolean = false,
    /** A spell whose required additional costs all are unpayable now. */
    val noPayableAdditionalCost: Boolean = false,
    /** The window and card state the difference appeared in. */
    val sample: String = "",
    /** The window shows an inactive action of this card and [kind] that another ability claimed. */
    val inactiveShown: Boolean = false,
    /** The named rule the projection dropped this candidate under. */
    val suppression: OfferSuppression? = null,
    /** What the projection saw when it published nothing for an unaccounted candidate. */
    val hint: String? = null,
    val rule: OfferDiffRule? = null,
)

/**
 * Expected differences between F and the published window. Each rule names the
 * bucket it applies to and why the difference is intended. A difference no rule
 * matches fails a strict run.
 */
enum class OfferDiffRule(
    val bucket: OfferDiffBucket,
    val reason: String,
) {
    InactiveUnaffordable(
        OfferDiffBucket.OfferedInactive,
        "Forge lists the ability without checking that its costs can be paid; Leyline's availability check rejects it, " +
            "and the client shows it as inactive",
    ) {
        override fun matches(entry: OfferDiffEntry) = entry.bucket == bucket
    },
    UnaffordableNotShown(
        OfferDiffBucket.ProjectionDrop,
        "Forge lists each cost of a card it cannot pay; Leyline shows one inactive action for the card " +
            "and none for the other unaffordable costs",
    ) {
        override fun matches(entry: OfferDiffEntry) = entry.bucket == bucket && entry.unaffordable && entry.inactiveShown
    },
    Suppressed(
        OfferDiffBucket.ProjectionDrop,
        "the projection dropped the candidate under a named suppression rule; the entry names the rule",
    ) {
        override fun matches(entry: OfferDiffEntry) = entry.bucket == bucket && entry.suppression != null
    },
    CostVariantSplit(
        OfferDiffBucket.OfferedNotInForge,
        "Leyline offers each additional-cost choice and each Jumpstart or Retrace payment as its own action; " +
            "Forge lists the ability once",
    ) {
        override fun matches(entry: OfferDiffEntry) = entry.bucket == bucket && entry.costVariant
    },
    IllegalOnStack(
        OfferDiffBucket.EnumerationGap,
        "Forge lists a cast whose permission or restrictions it checks only after the cast has started; " +
            "Leyline withholds the offer when that check would fail, such as a mana value condition " +
            "or a can't-be-cast restriction",
    ) {
        override fun matches(entry: OfferDiffEntry) = entry.bucket == bucket && entry.illegalOnStack
    },
    NoPayableAdditionalCost(
        OfferDiffBucket.EnumerationGap,
        "Forge lists a spell that requires one of several additional costs without checking them; " +
            "Leyline offers one action per payable additional cost, and none is payable",
    ) {
        override fun matches(entry: OfferDiffEntry) = entry.bucket == bucket && entry.noPayableAdditionalCost
    },
    ;

    abstract fun matches(entry: OfferDiffEntry): Boolean
}

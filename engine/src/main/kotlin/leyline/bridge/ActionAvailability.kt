package leyline.bridge

import forge.ai.ComputerUtilAbility
import forge.game.Game
import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.ability.effects.CharmEffect
import forge.game.card.Card
import forge.game.card.CardLists
import forge.game.card.CardPredicates
import forge.game.cost.Cost
import forge.game.cost.CostSacrifice
import forge.game.player.Player
import forge.game.spellability.AbilitySub
import forge.game.spellability.SpellAbility
import leyline.bridge.handoff.StrictPromptRefusalException
import forge.game.zone.ZoneType as ForgeZoneType

/** Whether a priority action can be paid for, as far as Leyline can tell before payment. */
internal enum class Affordability {
    Affordable,
    Unaffordable,

    /** A probe threw, so Leyline cannot tell; the action stays offered. */
    Unsure,
    ;

    val offered: Boolean get() = this != Unaffordable
}

/**
 * Shared executable-action checks for priority decisions and active action offers.
 *
 * An action is offered, and blocks automatic passing, when Forge's test payment
 * ([canPayMana]) pays it, and hidden when the test payment refuses it. A probe
 * that throws gives [Affordability.Unsure], which stays offered.
 */
internal object ActionAvailability {
    private val observer = ThreadLocal<((SpellAbility, Affordability) -> Unit)?>()

    fun canExecute(
        sa: SpellAbility,
        player: Player,
    ): Boolean = affordability(sa, player).offered

    /**
     * Timing, non-mana costs, targets and modes must pass; targets that depend on an
     * unannounced X may pass at any X the player could pay. Mana is affordable when
     * Forge's test payment pays it. A probe that throws is unsure.
     */
    fun affordability(
        sa: SpellAbility,
        player: Player,
    ): Affordability {
        val verdict =
            try {
                NonInteractiveScope.bestEffort {
                    sa.activatingPlayer = player
                    stableTapChecks(player.game) {
                        when {
                            !sa.canPlay() || sa.payCosts?.canPay(sa, player, false) == false -> Affordability.Unaffordable
                            hasLegalTargetsAndModes(sa) -> manaAffordability(sa, player)
                            hasUnannouncedManaX(sa) -> affordabilityWithAnnouncedX(sa, player)
                            else -> Affordability.Unaffordable
                        }
                    }
                }
            } catch (refusal: StrictPromptRefusalException) {
                throw refusal
            } catch (_: Exception) {
                Affordability.Unsure
            }
        observer.get()?.invoke(sa, verdict)
        return verdict
    }

    /**
     * Run [block], a batch of probes that leaves the game as it found it, with Forge remembering per-source mana
     * answers (can it become tapped, can a summoning-sick creature activate, which sources are available): every
     * mana probe asks them of every mana source, and on a board of many mana creatures they dominate. Forge forgets
     * them on any game event or static ability check.
     */
    fun <T> stableTapChecks(
        game: Game,
        block: () -> T,
    ): T = game.replacementHandler.withStableCantHappenChecks { block() }

    /** Run [block] while reporting each verdict on this thread to [onVerdict]. */
    fun <T> observing(
        onVerdict: (SpellAbility, Affordability) -> Unit,
        block: () -> T,
    ): T {
        val previous = observer.get()
        observer.set(onVerdict)
        try {
            return block()
        } finally {
            observer.set(previous)
        }
    }

    fun hasLegalTargetsAndModes(sa: SpellAbility): Boolean = hasLegalTargetsAndModes(sa, probe = null)

    /** [probe], when given, is an untracked copy of [sa] that the sequential search may reuse. */
    private fun hasLegalTargetsAndModes(
        sa: SpellAbility,
        probe: SpellAbility?,
    ): Boolean =
        (ComputerUtilAbility.isFullyTargetable(sa) || hasSequentialSingleTargets(sa, probe)) &&
            (sa.api != ApiType.Charm || CharmEffect.makePossibleOptions(sa).isNotEmpty())

    /**
     * Independent candidate counts can reject a child whose controller depends on an
     * unchosen parent target. Retry single-target chains in order on an untracked copy;
     * the offered ability must stay unselected. Other cardinalities retain Forge's probe.
     *
     * Forge clears only the root's targets when an activation goes on the stack, so sub-abilities
     * keep targets from the previous activation. Activation clears every link before choosing
     * (`SpellAbility.setupTargets`), so the probe clears the copy the same way.
     */
    private fun hasSequentialSingleTargets(
        sa: SpellAbility,
        reusableProbe: SpellAbility?,
    ): Boolean {
        val chain = generateSequence(sa) { it.subAbility }.filter { it.usesTargeting() }.toList()
        if (chain.isEmpty() ||
            chain.any { it.minTargets != 1 || it.targetRestrictions.getMaxTargets(it.hostCard, it) != 1 }
        ) {
            return false
        }
        val probe = reusableProbe ?: sa.copy(sa.hostCard, sa.activatingPlayer, true)
        generateSequence(probe) { it.subAbility }.forEach { it.clearTargets() }
        return selectSingleTargets(probe)
    }

    private fun selectSingleTargets(sa: SpellAbility?): Boolean {
        if (sa == null) return true
        if (!sa.usesTargeting()) return selectSingleTargets(sa.subAbility)
        return sa.targetRestrictions.getAllCandidates(sa).any { candidate ->
            sa.targets.add(candidate)
            try {
                selectSingleTargets(sa.subAbility)
            } finally {
                sa.resetTargets()
            }
        }
    }

    /**
     * Spree and tiered spells choose at least one mode, and each chosen mode adds its own cost
     * (CR 702.172a, 702.183a). Mode costs only add mana, so when exactly one mode is required the
     * spell is affordable when one possible mode is affordable on its own. Modes are probed in
     * order until one is affordable; a probe that throws counts as unsure for that mode only.
     */
    private fun manaAffordability(
        sa: SpellAbility,
        player: Player,
    ): Affordability {
        val modes = requiredCostedModes(sa) ?: return baseManaAffordability(sa, player)
        var best = Affordability.Unaffordable
        for (mode in modes) {
            val verdict =
                try {
                    baseManaAffordability(withChosenMode(sa, mode, player), player)
                } catch (refusal: StrictPromptRefusalException) {
                    throw refusal
                } catch (_: Exception) {
                    Affordability.Unsure
                }
            when (verdict) {
                Affordability.Affordable -> return Affordability.Affordable
                Affordability.Unsure -> best = Affordability.Unsure
                Affordability.Unaffordable -> Unit
            }
        }
        return best
    }

    /**
     * The possible modes when exactly one mode is required and some mode carries its own cost;
     * null otherwise. Other minimums keep the base cost check.
     */
    private fun requiredCostedModes(sa: SpellAbility): List<AbilitySub>? {
        if (sa.api != ApiType.Charm || sa.isCopied) return null
        val modes = CharmEffect.makePossibleOptions(sa)
        if (modes.none { it.hasParam("ModeCost") }) return null
        val minimum = AbilityUtils.calculateAmount(sa.hostCard, sa.getParam("MinCharmNum") ?: sa.getParamOrDefault("CharmNum", "1"), sa)
        return modes.takeIf { minimum == 1 }
    }

    /** An untracked copy of [sa] with [mode] chained as its only choice, as casting chains it. */
    private fun withChosenMode(
        sa: SpellAbility,
        mode: AbilitySub,
        player: Player,
    ): SpellAbility {
        val probe = sa.copy(sa.hostCard, player, true)
        probe.activatingPlayer = player
        probe.setSubAbility(null)
        CharmEffect.chainAbilities(probe, mutableListOf(mode))
        return probe
    }

    private fun baseManaAffordability(
        sa: SpellAbility,
        player: Player,
    ): Affordability = if (canPayMana(sa, player)) Affordability.Affordable else Affordability.Unaffordable

    private fun hasUnannouncedManaX(sa: SpellAbility): Boolean = sa.costHasManaX() && sa.xManaCostPaid == null

    /**
     * Targets such as "mana value X" are checked with the unannounced X counted as zero.
     * X is announced before targets are chosen, so the action is offered when some X the
     * player can pay gives it legal targets and its mana, X included, can be paid. The
     * search stops at the first X Forge's test payment refuses: a larger X costs more.
     * Each X is set on one untracked copy, which the sequential target search also
     * uses; the offered ability keeps X unannounced.
     */
    private fun affordabilityWithAnnouncedX(
        sa: SpellAbility,
        player: Player,
    ): Affordability {
        val probe = sa.copy(sa.hostCard, player, true)
        var best = Affordability.Unaffordable
        for (x in 1..MAX_PROBED_X) {
            probe.xManaCostPaid = x
            if (!canPayMana(probe, player)) break
            if (!hasLegalTargetsAndModes(probe, probe)) continue
            when (manaAffordability(probe, player)) {
                Affordability.Affordable -> return Affordability.Affordable
                Affordability.Unsure -> best = Affordability.Unsure
                Affordability.Unaffordable -> Unit
            }
        }
        return best
    }

    private const val MAX_PROBED_X = 99

    /**
     * The payment estimate [affordability] offers on: Forge's own test payment, which also counts
     * the payment-time reductions (Convoke, Improvise, Delve) and, for an X announced only for a
     * sacrifice, the reduction at some X from the largest the sacrifice can pay down to 1
     * ([canPayManaAtSomeSacrificeX]).
     */
    fun canPayMana(
        sa: SpellAbility,
        player: Player,
    ): Boolean = ActionManaCosts.canPayManaCost(sa, player) || canPayManaAtSomeSacrificeX(sa, player)

    /**
     * An X announced only for a non-mana cost part, such as "sacrifice any number" (Dargo, the Shipwrecker),
     * reduces the spell's mana cost through the card's own static. Forge's test payment is asked on an
     * untracked copy at each X from the largest Forge says the non-mana parts can pay
     * (`Cost.getMaxForNonManaX`) down to 1; the offered ability keeps X unannounced.
     *
     * Mana is paid before the sacrifice, so a victim may still tap for mana, but one whose mana ability
     * sacrifices itself (a Treasure) cannot pay and be sacrificed too. At each X the other victims are
     * sacrificed first and only the self-sacrificing ones still needed, colourless-only ones first, are
     * kept out of the probe as already used to pay. A mana ability that sacrifices another permanent (Ashnod's Altar) could eat
     * a victim, so with one on the battlefield the probe does not run and the plain refusal stands.
     */
    private fun canPayManaAtSomeSacrificeX(
        sa: SpellAbility,
        player: Player,
    ): Boolean {
        val cost = sa.payCosts ?: return false
        if (sa.xManaCostPaid != null || sa.costHasManaX() || !cost.hasXInAnyCostPart() || sa.getSVar("X") != "Count\$xPaid") {
            return false
        }
        val maxX = cost.getMaxForNonManaX(sa, player, false)?.takeIf { it > 0 } ?: return false
        val battlefield = player.getCardsIn(ForgeZoneType.Battlefield)
        if (battlefield.any { card -> card.manaAbilities.any { sacrificeParts(it).any { part -> !part.payCostFromSource() } } }) {
            return false
        }
        val (selfSacrificing, others) =
            sacrificeVictims(cost, sa, player, battlefield)
                .partition(::sacrificesItselfForMana)
                .let { (self, rest) -> self.sortedBy(::makesColouredMana) to rest }
        return (maxX downTo 1).any { x ->
            val probe = sa.copy(sa.hostCard, player, true)
            probe.xManaCostPaid = x
            val reserved = selfSacrificing.take((x - others.size).coerceAtLeast(0))
            val wasUsed = reserved.associateWith(Card::isUsedToPay)
            reserved.forEach { it.setUsedToPay(true) }
            try {
                ActionManaCosts.canPayManaCost(probe, player)
            } finally {
                wasUsed.forEach { (card, used) -> card.setUsedToPay(used) }
            }
        }
    }

    /** The permanents an X-sized sacrifice in [cost] may take, by Forge's valid-card and can-be-sacrificed checks. */
    private fun sacrificeVictims(
        cost: Cost,
        sa: SpellAbility,
        player: Player,
        battlefield: Iterable<Card>,
    ): List<Card> =
        cost.costParts
            .filterIsInstance<CostSacrifice>()
            .filter { it.amount == "X" && !it.payCostFromSource() }
            .flatMap { part ->
                CardLists
                    .getValidCards(battlefield, part.type.split(";").toTypedArray(), player, sa.hostCard, sa)
                    .filter(CardPredicates.canBeSacrificedBy(sa, false))
            }.distinct()

    private fun sacrificeParts(ability: SpellAbility): List<CostSacrifice> =
        ability.payCosts
            ?.costParts
            .orEmpty()
            .filterIsInstance<CostSacrifice>()

    private fun sacrificesItselfForMana(card: Card): Boolean =
        card.manaAbilities.any { ability -> sacrificeParts(ability).any { it.payCostFromSource() } }

    private fun makesColouredMana(card: Card): Boolean =
        card.manaAbilities.any { ability ->
            ability.manaPart?.let { it.isAnyMana || it.isComboMana || it.origProduced.any { c -> c in "WUBRG" } } == true
        }
}

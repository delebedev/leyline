package leyline.bridge

import forge.ai.ComputerUtilAbility
import forge.game.Game
import forge.game.GameActionUtil
import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.ability.effects.CharmEffect
import forge.game.cost.Cost
import forge.game.player.Player
import forge.game.spellability.AbilitySub
import forge.game.spellability.OptionalCost
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import leyline.bridge.handoff.StrictPromptRefusalException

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
     * Timing, non-mana costs, targets and modes must pass; targets that depend on a choice made
     * before targets (an optional cost, an unannounced X) may pass at any such choice the player
     * could pay. Mana is affordable when
     * Forge's test payment pays it. A probe that throws is unsure.
     */
    fun affordability(
        sa: SpellAbility,
        player: Player,
        allowPreTargetChoices: Boolean = true,
        requirePositiveManaX: Boolean = false,
    ): Affordability {
        val verdict =
            try {
                NonInteractiveScope.bestEffort {
                    sa.activatingPlayer = player
                    stableTapChecks(player.game) {
                        when {
                            !sa.canActivate() || !canPayCosts(sa, player) -> Affordability.Unaffordable
                            requirePositiveManaX -> affordabilityWithPositiveManaX(sa, player)
                            hasLegalTargetsAndModes(sa) -> manaAffordability(sa, player)
                            allowPreTargetChoices -> affordabilityWithPreTargetChoices(sa, player)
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

    /** Forge's discard cost reads the host's colors. Check the half as cast, without changing the target probe's source. */
    private fun canPayCosts(
        sa: SpellAbility,
        player: Player,
    ): Boolean {
        val host = sa.hostCard
        val castFace =
            if (sa.isSpell && host.isSplitCard && host.isInZone(ZoneType.Hand)) {
                sa.getAlternateHost(host)?.let { sa.copy(it, true) } ?: sa
            } else {
                sa
            }
        return castFace.payCosts?.canPay(castFace, player, false) != false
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
    ): Boolean {
        val aura = onAuraFace(sa) ?: return legalTargetsAndModes(sa, probe)
        return legalTargetsAndModes(aura, aura)
    }

    /**
     * An untracked copy of an Aura spell on its host as the face being cast, or null when [sa] is no Aura
     * spell or its host already shows that face. What an Aura may target is its host's Enchant ability,
     * which a disturb card in the graveyard has only on its back face. Every other spell keeps its real
     * host: Forge compares that card with each candidate and reads its zone, and a copy fails both.
     */
    private fun onAuraFace(sa: SpellAbility): SpellAbility? {
        if (!sa.isSpell || sa.api != ApiType.Attach) return null
        val host = sa.getAlternateHost(sa.hostCard)?.takeIf { it !== sa.hostCard && it.isAura } ?: return null
        return sa.copy(host, sa.activatingPlayer, true)
    }

    private fun legalTargetsAndModes(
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
    ): Affordability =
        if (canPayMana(sa, player) ||
            canPayWithHarmonizeTap(sa, player)
        ) {
            Affordability.Affordable
        } else {
            Affordability.Unaffordable
        }

    /**
     * Harmonize lets the caster tap an untapped creature they control as they choose costs; its power
     * reduces the generic cost (CR 702.180a-b). Forge adds that tap as an extra cost when the cast
     * starts, so a test payment of the harmonize cast alone never counts the reduction. Each power
     * a creature of the player's has is tried the way Forge adds it.
     */
    private fun canPayWithHarmonizeTap(
        sa: SpellAbility,
        player: Player,
    ): Boolean {
        if (!sa.isHarmonize || sa.keyword == null || sa.hasOptionalKeywordAmount(sa.keyword)) return false
        // Forge's payment plan does not hold back the creature the tap cost names, so a creature that
        // also makes mana could be counted twice: only creatures without mana abilities are tried.
        val powers =
            player.creaturesInPlay
                .filter { it.manaAbilities.isEmpty() }
                .map { it.netPower }
                .filter { it > 0 }
                .distinct()
                .sortedDescending()
        return powers.any { power ->
            val tapped = sa.copy(sa.hostCard, player, true)
            tapped.payCosts.add(Cost("tapXType<1/Creature.powerEQ$power/creature for Harmonize>", false))
            tapped.setOptionalKeywordAmount(sa.keyword, power)
            tapped.payCosts.canPay(tapped, player, false) && canPayMana(tapped, player)
        }
    }

    /**
     * Casting chooses optional costs such as kicker, then announces X, before it chooses targets
     * (CR 601.2b-c), and either can change which targets are legal: kicked Tear Asunder may exile
     * a creature, and Chthonian Nightmare's X, paid in energy, sets the mana value it returns.
     * When the targets fail with no optional cost and X unannounced, the action is affordable
     * when some optional cost, then some X, gives it legal targets and the whole cost can be paid.
     */
    private fun affordabilityWithPreTargetChoices(
        sa: SpellAbility,
        player: Player,
    ): Affordability {
        var best = Affordability.Unaffordable
        for (choice in listOf(sa) + withOneOptionalCost(sa, player)) {
            val verdict =
                when {
                    choice !== sa && choice.payCosts?.canPay(choice, player, false) == false -> Affordability.Unaffordable
                    choice !== sa && hasLegalTargetsAndModes(choice) -> manaAffordability(choice, player)
                    hasUnannouncedX(choice) -> affordabilityWithAnnouncedX(choice, player)
                    else -> Affordability.Unaffordable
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
     * Copies of [sa], one per optional cost Forge offers it as it is cast, made the way Forge's
     * cast makes them (each takes an ability id). Only a spell whose targets fail without one gets
     * here. Jumpstart and Retrace are casts from the graveyard with their own offer, not a choice
     * made while casting.
     */
    private fun withOneOptionalCost(
        sa: SpellAbility,
        player: Player,
    ): List<SpellAbility> {
        if (!sa.isSpell) return emptyList()
        return GameActionUtil
            .getOptionalCostValues(sa)
            .filter { it.type != OptionalCost.Jumpstart && it.type != OptionalCost.Retrace }
            .map { GameActionUtil.addOptionalCosts(sa, listOf(it)).also { copy -> copy.activatingPlayer = player } }
    }

    /**
     * X is still to be announced: in the mana cost, or in another cost part that pays X and that
     * the ability reads back as the X paid (Chthonian Nightmare's `PayEnergy<X>`).
     */
    private fun hasUnannouncedX(sa: SpellAbility): Boolean = sa.xManaCostPaid == null && (sa.costHasManaX() || hasNonManaX(sa))

    private fun affordabilityWithPositiveManaX(
        sa: SpellAbility,
        player: Player,
    ): Affordability =
        when {
            !sa.costHasManaX() -> Affordability.Unaffordable
            sa.xManaCostPaid == null -> affordabilityWithAnnouncedX(sa, player, checkStackRestrictions = true)
            sa.xManaCostPaid > 0 && passesAnnouncedCastChecks(sa) && hasLegalTargetsAndModes(sa) -> manaAffordability(sa, player)
            else -> Affordability.Unaffordable
        }

    // Matches the plain `Count$xPaid` read-back only; a derived X (`Count$xPaid/Twice`) is left unoffered.
    private fun hasNonManaX(sa: SpellAbility): Boolean = sa.payCosts?.hasXInAnyCostPart() == true && sa.getSVar("X") == "Count\$xPaid"

    /**
     * Targets such as "mana value X" are checked with the unannounced X counted as zero.
     * X is announced before targets are chosen, so the action is offered when some X the
     * player can pay gives it legal targets and its mana, X included, can be paid. The
     * search stops at the first X Forge's test payment refuses: a larger X costs more. An X
     * paid by a cost other than mana goes no higher than Forge's limit for that cost.
     * Each X is set on one untracked copy, which the sequential target search also
     * uses; the offered ability keeps X unannounced.
     */
    private fun affordabilityWithAnnouncedX(
        sa: SpellAbility,
        player: Player,
        checkStackRestrictions: Boolean = false,
    ): Affordability {
        val probe = sa.copy(sa.hostCard, player, true)
        val maxX = if (sa.costHasManaX()) MAX_PROBED_X else minOf(MAX_PROBED_X, sa.payCosts.getMaxForNonManaX(sa, player, false) ?: 0)
        val bounds = if (checkStackRestrictions) AbilityUtils.getAnnouncementBounds(probe, "X") else null
        val firstX = maxOf(1, bounds?.minimum ?: 1)
        val lastX = minOf(maxX, bounds?.maximum ?: maxX)
        var best = Affordability.Unaffordable
        for (x in firstX..lastX) {
            probe.xManaCostPaid = x
            if (!canPayMana(probe, player)) break
            if (checkStackRestrictions && !passesAnnouncedCastChecks(probe)) continue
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
     * sacrifice that reduces the cost, the reduction at some X Forge finds payable.
     */
    fun canPayMana(
        sa: SpellAbility,
        player: Player,
    ): Boolean = ActionManaCosts.canPayManaCost(sa, player)
}

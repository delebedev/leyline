package leyline.bridge

import forge.ai.ComputerUtilMana
import forge.card.MagicColor
import forge.card.mana.ManaCost
import forge.card.mana.ManaCostShard
import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardCollection
import forge.game.card.CardCopyService
import forge.game.cost.CostAdjustment
import forge.game.mana.ManaConversionMatrix
import forge.game.mana.ManaCostBeingPaid
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.spellability.TargetChoices
import forge.game.staticability.StaticAbilityLayer
import forge.game.staticability.StaticAbilityMode
import leyline.bridge.handoff.StrictPromptRefusalException
import leyline.bridge.types.ManaColorMapping
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ManaRequirement
import forge.game.zone.ZoneType as ForgeZoneType

/**
 * Shared mana-cost support for action emission.
 *
 * Owns affordability helpers, two-generic hybrid fallback, effective-cost
 * calculation, and proto mana-requirement conversion, which keeps hybrid and
 * Phyrexian symbols. Cost adjustment may
 * temporarily seed Forge activation context; [computeEffectiveCost] restores
 * those fields before returning.
 */
internal object ActionManaCosts {
    fun canPayManaCost(
        sa: SpellAbility,
        player: Player,
    ): Boolean = withStackCostAbility(sa, player) { canPayManaCostInContext(it, player) }

    private fun canPayManaCostInContext(
        sa: SpellAbility,
        player: Player,
    ): Boolean =
        affordabilityProbe(
            probe = {
                // Forge's payment probe re-runs cost adjustment, which consults
                // the controller for payment-time reductions (Delve, Convoke,
                // Waterbend). Payability wants the best case the board allows,
                // answered deterministically — never a prompt.
                preservingPaymentProbeState(sa, player) {
                    NonInteractiveScope.bestEffort {
                        ComputerUtilMana.canPayManaCost(sa, player, 0, false) ||
                            canPayEquipForLegalTarget(sa, player)
                    }
                } ||
                    canPayOrTwoGenericManaCost(sa, player) ||
                    canPayManaCostWithLife(sa, player)
            },
            fallback = { canPayOrTwoGenericManaCost(sa, player) || canPayManaCostWithLife(sa, player) },
        )

    /**
     * A hybrid Phyrexian symbol such as `{G/W/P}` has no player choice. Automatic payment pays each
     * with mana of one of its colours while the rest of [toPay] stays payable with mana, and otherwise
     * with 2 life, so it never spends a source on it that another symbol needs. Removes the symbols
     * paid with life from [toPay] and returns how many; null when [toPay] has no such symbol.
     */
    internal fun payHybridPhyrexianWithLifeWhereNeeded(
        toPay: ManaCostBeingPaid,
        sa: SpellAbility,
        player: Player,
        effect: Boolean,
    ): Int? {
        val shards = toPay.getUnpaidShards().filter { it.isPhyrexian && !it.isMonoColor }
        if (shards.isEmpty()) return null
        var paidWithLife = 0
        for (shard in shards) {
            if (canPayWithManaOnly(ManaCostBeingPaid(toPay), sa, player, effect)) break
            toPay.decreaseShard(shard, 1)
            paidWithLife++
        }
        return paidWithLife
    }

    /** Runs [block] with Forge's automatic payment told to pay no Phyrexian symbol with life. */
    internal inline fun <T> withoutPhyrexianLife(
        sa: SpellAbility,
        block: () -> T,
    ): T {
        val priorPolicy = sa.getParam("AIPhyrexianPayment")
        sa.putParam("AIPhyrexianPayment", "Never")
        try {
            return block()
        } finally {
            if (priorPolicy == null) sa.removeParam("AIPhyrexianPayment") else sa.putParam("AIPhyrexianPayment", priorPolicy)
        }
    }

    /** Whether [remaining] can be paid with mana alone, no symbol paid with life; leaves no payment state behind. */
    internal fun canPayWithManaOnly(
        remaining: ManaCostBeingPaid,
        sa: SpellAbility,
        player: Player,
        effect: Boolean = false,
    ): Boolean =
        preservingPaymentProbeState(sa, player) {
            withoutPhyrexianLife(sa) {
                NonInteractiveScope.bestEffort {
                    affordabilityProbe(
                        probe = { ComputerUtilMana.canPayManaCost(remaining, sa, player, effect) },
                        fallback = { false },
                    )
                }
            }
        }

    private fun canPayManaCostWithLife(
        sa: SpellAbility,
        player: Player,
    ): Boolean {
        // Mana-first probing can spend sources needed by generic costs before choosing life.
        val cost = computeEffectiveCost(sa, player) ?: return false
        val lifePayable =
            cost
                .filter { isLifePayable(it, player) }
                .groupingBy { it }
                .eachCount()
                .entries
                .toList()
        if (lifePayable.isEmpty()) return false

        fun payable(
            index: Int,
            remaining: ManaCostBeingPaid,
            life: Int,
        ): Boolean {
            if (!player.canPayLife(life, false, sa)) return false
            if (index == lifePayable.size) return canPayWithManaOnly(remaining, sa, player)
            val (shard, count) = lifePayable[index]
            return (0..count).any { paidWithLife ->
                val candidate = ManaCostBeingPaid(remaining)
                candidate.decreaseShard(shard, paidWithLife)
                payable(index + 1, candidate, life + paidWithLife * 2)
            }
        }

        return payable(0, ManaCostBeingPaid(cost), 0)
    }

    /**
     * The smallest X [sa] may announce: 1 when X can't be 0. Same precedence as Forge's
     * `AbilityUtils.getAnnouncementBounds`: an `XMin` parameter, else the mana cost's `XMin`.
     */
    fun minimumX(sa: SpellAbility): Int = sa.getParam("XMin")?.toIntOrNull() ?: sa.payCosts?.costMana?.xMin ?: 0

    /**
     * A symbol the player may pay with 2 life: Phyrexian mana (CR 107.4f), or {B} while a
     * static grants `PayLifeInsteadOf:B` (K'rrik, Son of Yawgmoth).
     */
    fun isLifePayable(
        shard: ManaCostShard,
        player: Player,
    ): Boolean = shard.isPhyrexian || shard == ManaCostShard.BLACK && player.hasKeyword("PayLifeInsteadOf:B")

    private fun canPayEquipForLegalTarget(
        sa: SpellAbility,
        player: Player,
    ): Boolean {
        if (!sa.isEquip || sa.targets.size != 0) return false
        val originalTargets = sa.targets
        try {
            // The offer needs one payable target; actual payment uses the player's selected target.
            return player.game.getCardsIn(ForgeZoneType.Battlefield).any { candidate ->
                sa.targets = TargetChoices()
                if (!sa.canTarget(candidate)) {
                    false
                } else {
                    sa.targets.add(candidate)
                    ComputerUtilMana.canPayManaCost(sa, player, 0, false)
                }
            }
        } finally {
            sa.targets = originalTargets
        }
    }

    /** Runs a Forge payment probe; a Forge exception gives [fallback], a strict prompt refusal still throws. */
    internal fun <T> affordabilityProbe(
        probe: () -> T,
        fallback: () -> T,
    ): T =
        try {
            probe()
        } catch (refusal: StrictPromptRefusalException) {
            throw refusal
        } catch (_: Exception) {
            fallback()
        }

    fun canPayWithPaymentSourceReducer(
        sa: SpellAbility,
        player: Player,
        artifacts: Boolean,
        creatures: Boolean,
    ): Boolean {
        val cost = computeEffectiveCost(sa, player) ?: return false
        val sourceColors = (floatingManaColors(player, sa) + availableManaSourceColors(player, sa)).toMutableList()
        val reducerColors =
            player
                .getZone(ForgeZoneType.Battlefield)
                .cards
                .mapNotNull { card ->
                    val eligible = !card.isTapped && ((artifacts && card.isArtifact) || (creatures && card.isCreature))
                    if (eligible) card.color.toProtoManaColors() else null
                }.toMutableList()

        fun canPayColor(color: ManaColor): Boolean {
            val index = sourceColors.indexOfFirst { ManaColor.Generic in it || color in it }
            if (index >= 0) {
                sourceColors.removeAt(index)
                return true
            }
            if (!creatures) return false
            val convokeIndex = reducerColors.indexOfFirst { color in it }
            if (convokeIndex < 0) return false
            reducerColors.removeAt(convokeIndex)
            return true
        }

        for (shard in cost) {
            // X is chosen during payment; zero is always a legal choice here.
            if (shard == ManaCostShard.X) continue
            val color = ManaColorMapping.fromShard(shard) ?: continue
            if (color != ManaColor.Generic && !canPayColor(color)) return false
        }
        return cost.genericCost <= sourceColors.size + reducerColors.size
    }

    /** One single-colour source per floating mana; colourless mana pays generic only. */
    private fun floatingManaColors(
        player: Player,
        payingAbility: SpellAbility,
    ): List<Set<ManaColor>> =
        player.manaPool.filter { it.meetsManaRestrictions(payingAbility) }.map { mana ->
            ManaColorMapping.fromProduced(MagicColor.toShortString(mana.color))?.let(::setOf) ?: setOf(ManaColor.Colorless_afc9)
        }

    private fun forge.card.ColorSet.toProtoManaColors(): Set<ManaColor> =
        buildSet {
            if (hasWhite()) add(ManaColor.White_afc9)
            if (hasBlue()) add(ManaColor.Blue_afc9)
            if (hasBlack()) add(ManaColor.Black_afc9)
            if (hasRed()) add(ManaColor.Red_afc9)
            if (hasGreen()) add(ManaColor.Green_afc9)
        }

    fun canPayManaCostPairsWithGenericReduction(
        cost: List<Pair<ManaColor, Int>>,
        player: Player,
        genericReduction: Int,
    ): Boolean {
        val sourceColors = availableManaSourceColors(player).toMutableList()

        fun canPayColor(color: ManaColor): Boolean {
            val index = sourceColors.indexOfFirst { ManaColor.Generic in it || color in it }
            if (index < 0) return false
            sourceColors.removeAt(index)
            return true
        }

        var genericCost = 0
        for ((color, count) in cost) {
            if (color == ManaColor.Generic) {
                genericCost += count
            } else {
                repeat(count) {
                    if (!canPayColor(color)) return false
                }
            }
        }
        return (genericCost - genericReduction).coerceAtLeast(0) <= sourceColors.size
    }

    @Suppress("CyclomaticComplexMethod")
    private fun canPayOrTwoGenericManaCost(
        sa: SpellAbility,
        player: Player,
    ): Boolean {
        val cost = computeEffectiveCost(sa, player) ?: return false
        val hybridColors = cost.mapNotNull { ManaColorMapping.fromOrTwoGenericShard(it) }
        if (hybridColors.isEmpty() ||
            cost.any {
                ManaColorMapping.fromOrTwoGenericShard(it) == null && ManaColorMapping.fromShard(it) == null
            }
        ) {
            return false
        }

        val coloredRequirements =
            cost.mapNotNull { shard ->
                if (ManaColorMapping.fromOrTwoGenericShard(shard) == null) ManaColorMapping.fromShard(shard) else null
            }
        val sourceColors = availableManaSourceColors(player, sa)
        if (sourceColors.isEmpty()) return false

        fun canPayColor(
            sourceIndex: Int,
            color: ManaColor,
        ): Boolean = ManaColor.Generic in sourceColors[sourceIndex] || color in sourceColors[sourceIndex]

        fun payGeneric(
            needed: Int,
            used: BooleanArray,
            then: () -> Boolean,
        ): Boolean {
            if (needed == 0) return then()
            for (i in sourceColors.indices) {
                if (used[i]) continue
                used[i] = true
                if (payGeneric(needed - 1, used, then)) return true
                used[i] = false
            }
            return false
        }

        fun payHybrids(
            index: Int,
            used: BooleanArray,
        ): Boolean {
            if (index == hybridColors.size) {
                return payGeneric(cost.genericCost, used) { true }
            }
            val color = hybridColors[index]
            for (i in sourceColors.indices) {
                if (used[i] || !canPayColor(i, color)) continue
                used[i] = true
                if (payHybrids(index + 1, used)) return true
                used[i] = false
            }
            return payGeneric(2, used) { payHybrids(index + 1, used) }
        }

        fun payColored(
            index: Int,
            used: BooleanArray,
        ): Boolean {
            if (index == coloredRequirements.size) return payHybrids(0, used)
            val color = coloredRequirements[index]
            for (i in sourceColors.indices) {
                if (used[i] || !canPayColor(i, color)) continue
                used[i] = true
                if (payColored(index + 1, used)) return true
                used[i] = false
            }
            return false
        }

        return payColored(0, BooleanArray(sourceColors.size))
    }

    private fun availableManaSourceColors(
        player: Player,
        payingAbility: SpellAbility? = null,
    ): List<Set<ManaColor>> =
        player
            .getZone(ForgeZoneType.Battlefield)
            .cards
            .filterNot { it.isTapped }
            .mapNotNull { card ->
                val plannerAbilities = ComputerUtilMana.getAIPlayableMana(card).toSet()
                getPlayableManaAbilities(card, player)
                    .filter { it in plannerAbilities }
                    .flatMap { sa ->
                        val mana = sa.manaPart ?: return@flatMap emptyList()
                        if (payingAbility != null && !mana.meetsManaRestrictions(payingAbility)) {
                            return@flatMap emptyList()
                        }
                        val produced = if (mana.isComboMana) mana.getComboColors(sa) else mana.origProduced
                        produced.split(" ").mapNotNull { producedToManaColor(it) }
                    }.toSet()
                    .takeIf { it.isNotEmpty() }
            }

    /**
     * With [expandAnnouncedX], an announced X becomes mana before cost adjustment, as in
     * payment, so reductions can apply to it. With [minimumX], an unannounced X does the same at its
     * smallest legal value. Otherwise X stays symbolic.
     */
    fun computeEffectiveCost(
        sa: SpellAbility,
        player: Player,
        expandAnnouncedX: Boolean = false,
        minimumX: Boolean = false,
    ): ManaCost? = withStackCostAbility(sa, player) { computeEffectiveCostInContext(it, player, expandAnnouncedX, minimumX) }

    private fun computeEffectiveCostInContext(
        sa: SpellAbility,
        player: Player,
        expandAnnouncedX: Boolean,
        minimumX: Boolean,
    ): ManaCost? {
        val baseCost = sa.payCosts ?: return null
        val hostCard = sa.hostCard
        val originalActivator = sa.activatingPlayer
        if (originalActivator == null) sa.setActivatingPlayer(player)
        val originalCastFrom = hostCard.castFrom
        val seededCastFrom =
            hostCard.isCommander &&
                originalCastFrom == null &&
                hostCard.zone?.zoneType == ForgeZoneType.Command
        if (seededCastFrom) hostCard.setCastFrom(hostCard.zone)
        try {
            // Quiet scope: cost adjustment consults the controller for
            // payment-time reductions (Delve, Convoke, Waterbend, Offering).
            // The effective cost is the cost after state-derived
            // modifications only — payment choices belong to the payment
            // prompt, so every one answers "nothing chosen" here.
            return preservingPaymentProbeState(sa, player) {
                NonInteractiveScope.quiet {
                    val adjusted = CostAdjustment.adjust(baseCost, sa, false)
                    val manaCost = adjusted.totalMana ?: return@quiet null
                    if (manaCost.isNoCost) return@quiet null
                    val beingPaid = ManaCostBeingPaid(manaCost)
                    val announcedX = sa.xManaCostPaid
                    if (expandAnnouncedX && announcedX != null) beingPaid.setXManaCostPaid(announcedX, sa.xColor)
                    if (minimumX && announcedX == null) beingPaid.setXManaCostPaid(ActionManaCosts.minimumX(sa), sa.xColor)
                    CostAdjustment.adjust(beingPaid, sa, player, null, true, false)
                    beingPaid.toManaCost()
                }
            }
        } finally {
            if (seededCastFrom) hostCard.setCastFrom(originalCastFrom)
            if (originalActivator == null) sa.setActivatingPlayer(null)
        }
    }

    private fun <T> withStackCostAbility(
        sa: SpellAbility,
        player: Player,
        probe: (SpellAbility) -> T,
    ): T {
        val host = sa.hostCard
        val game = player.game
        if (!sa.isSpell ||
            host.isInZone(ForgeZoneType.Stack) ||
            !game.action.hasStaticAbilityAffectingZone(ForgeZoneType.Stack, StaticAbilityLayer.ABILITIES)
        ) {
            return probe(sa)
        }

        // Stack-only keyword grants must exist before projecting their cost and affordability.
        val preview = CardCopyService.getLKICopy(sa.getAlternateHost(host) ?: host)
        val previewAbility = sa.copy(preview, true)
        previewAbility.setActivatingPlayer(player)
        preview.setLastKnownZone(game.stackZone)
        preview.setCastFrom(host.castFrom ?: host.zone)
        preview.setCastSA(previewAbility)
        preview.clearStaticChangedCardKeywords(false)
        game.tracker.freeze()
        try {
            game.action.checkStaticAbilities(false, mutableSetOf(preview), CardCollection(preview))
            return probe(previewAbility)
        } finally {
            try {
                game.action.checkStaticAbilities(false)
            } finally {
                game.tracker.unfreeze()
            }
        }
    }

    internal inline fun <T> preservingPaymentProbeState(
        sa: SpellAbility,
        player: Player,
        block: () -> T,
    ): T {
        val sacrificedAsOffering = sa.sacrificedAsOffering
        val sacrificedAsEmerge = sa.sacrificedAsEmerge
        val tappedForConvoke = CardCollection(sa.tappedForConvoke)
        val host = sa.hostCard
        val delved = host?.let { CardCollection(it.delved) }
        val usedToPay =
            player.game
                .getCardsIn(ForgeZoneType.Battlefield)
                .associateWith(Card::isUsedToPay)
        // A probe may accept an optional mana conversion: Forge then widens the live pool's
        // matrix and remembers the spell on the static's host. The real payment asks again.
        val conversion = ManaConversionMatrix().apply { restoreColorReplacements() }
        conversion.applyCardMatrix(player.manaPool)
        val conversionHosts =
            player.game
                .getCardsIn(ForgeZoneType.STATIC_ABILITIES_SOURCE_ZONES)
                .filter { card -> card.staticAbilities.any { it.checkMode(StaticAbilityMode.ManaConvert) && it.hasParam("Optional") } }
                .associateWith { it.remembered.toList() }

        try {
            return block()
        } finally {
            player.manaPool.restoreColorReplacements()
            player.manaPool.applyCardMatrix(conversion)
            conversionHosts.forEach { (card, remembered) ->
                card.clearRemembered()
                card.addRemembered(remembered)
            }
            if (sacrificedAsOffering == null) sa.resetSacrificedAsOffering() else sa.setSacrificedAsOffering(sacrificedAsOffering)
            if (sacrificedAsEmerge == null) sa.resetSacrificedAsEmerge() else sa.setSacrificedAsEmerge(sacrificedAsEmerge)
            sa.clearTappedForConvoke()
            tappedForConvoke.forEach(sa::addTappedForConvoke)
            if (host != null && delved != null) {
                host.clearDelved()
                delved.forEach(host::addDelved)
            }
            usedToPay.forEach { (card, wasUsed) -> card.setUsedToPay(wasUsed) }
        }
    }

    fun forgeManaCostToPairs(manaCost: ManaCost): List<Pair<ManaColor, Int>> = ManaColorMapping.deriveManaCostWithGenericLast(manaCost)

    fun addManaCostFromForge(
        manaCost: ManaCost,
        actionBuilder: Action.Builder,
        abilityGrpId: Int? = null,
    ) {
        forgeManaCostToRequirements(manaCost, abilityGrpId).forEach(actionBuilder::addManaCost)
    }

    fun forgeManaCostToRequirements(
        manaCost: ManaCost,
        abilityGrpId: Int? = null,
    ): List<ManaRequirement> {
        if (manaCost.none { ManaColorMapping.fromOrTwoGenericShard(it) != null }) {
            return aggregatedManaRequirements(manaCost, abilityGrpId)
        }
        val result = mutableListOf<ManaRequirement.Builder>()
        // Identical two-colour hybrid or Phyrexian symbols share one requirement, at the first symbol's position.
        val shared = mutableMapOf<List<ManaColor>, ManaRequirement.Builder>()
        for (shard in manaCost) {
            val sharedColors = ManaColorMapping.fromTwoColorHybridShard(shard) ?: ManaColorMapping.fromPhyrexianShard(shard)
            val existing = sharedColors?.let(shared::get)
            if (existing != null) {
                existing.setCount(existing.count + 1)
                continue
            }
            val colors =
                ManaColorMapping.fromOrTwoGenericShard(shard)?.let { listOf(ManaColor.TwoGeneric, it) }
                    ?: sharedColors
                    ?: ManaColorMapping.fromShard(shard)?.let(::listOf)
                    ?: continue
            val req = ManaRequirement.newBuilder().setCount(1).addAllColor(colors)
            if (abilityGrpId != null) req.setAbilityGrpId(abilityGrpId)
            if (sharedColors != null) shared[sharedColors] = req
            result.add(req)
        }
        val generic = manaCost.genericCost
        if (generic > 0) {
            val req = ManaRequirement.newBuilder().addColor(ManaColor.Generic).setCount(generic)
            if (abilityGrpId != null) req.setAbilityGrpId(abilityGrpId)
            result.add(req)
        }
        return result.map { it.build() }
    }

    private fun aggregatedManaRequirements(
        manaCost: ManaCost,
        abilityGrpId: Int?,
    ): List<ManaRequirement> {
        val result = mutableListOf<ManaRequirement>()
        for ((color, count) in ManaColorMapping.colorCounts(manaCost)) {
            val req = ManaRequirement.newBuilder().addColor(color).setCount(count)
            if (abilityGrpId != null) req.setAbilityGrpId(abilityGrpId)
            result.add(req.build())
        }
        // One requirement per two-colour hybrid symbol kind, carrying both colours, then one per Phyrexian
        // symbol kind, carrying its colours followed by Phyrexian.
        val hybrids = manaCost.mapNotNull(ManaColorMapping::fromTwoColorHybridShard).groupingBy { it }.eachCount()
        val phyrexian = manaCost.mapNotNull(ManaColorMapping::fromPhyrexianShard).groupingBy { it }.eachCount()
        for ((colors, count) in hybrids + phyrexian) {
            val req = ManaRequirement.newBuilder().addAllColor(colors).setCount(count)
            if (abilityGrpId != null) req.setAbilityGrpId(abilityGrpId)
            result.add(req.build())
        }
        val generic = manaCost.genericCost
        if (generic > 0) {
            val req = ManaRequirement.newBuilder().addColor(ManaColor.Generic).setCount(generic)
            if (abilityGrpId != null) req.setAbilityGrpId(abilityGrpId)
            result.add(req.build())
        }
        return result
    }

    fun producedToManaColor(produced: String): ManaColor? = ManaColorMapping.fromProduced(produced)

    /**
     * Every mana one activation of a fixed-output ability makes, as produced tokens, such as `W B` for a
     * Signet or `C C` for Sol Ring. Null when the ability chooses or reflects its colour.
     */
    fun fixedManaTokens(sa: SpellAbility): List<String>? {
        if (sa.api == ApiType.ManaReflected) return null
        val mana = sa.manaPart ?: return null
        if (mana.isComboMana || mana.isAnyMana) return null
        val tokens = mana.origProduced.split(" ").filter { it.isNotBlank() }
        if (tokens.isEmpty() || tokens.any { producedToManaColor(it) == null }) return null
        val amount = AbilityUtils.calculateAmount(sa.hostCard, sa.getParamOrDefault("Amount", "1"), sa)
        return if (amount < 1) null else List(amount) { tokens }.flatten()
    }
}

package leyline.bridge.coord

import forge.ai.ComputerUtilMana
import forge.ai.PlayerControllerAi
import forge.card.mana.ManaCost
import forge.card.mana.ManaCostShard
import forge.game.card.Card
import forge.game.card.CardCollection
import forge.game.card.CardCollectionView
import forge.game.cost.Cost
import forge.game.cost.CostPartMana
import forge.game.cost.CostPayLife
import forge.game.cost.CostPayment
import forge.game.mana.ManaConversionMatrix
import forge.game.mana.ManaCostBeingPaid
import forge.game.player.Player
import forge.game.spellability.OptionalCostValue
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbilityManaConvert
import leyline.bridge.ActionManaCosts
import leyline.bridge.NonInteractiveScope
import leyline.bridge.handoff.FinalManaSourcePaymentEntryValue
import leyline.bridge.handoff.FinalManaSourcePaymentValue
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.handoff.OptionalActionGate
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.PromptRouteResolver
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.interaction.ConvokeOrImproviseCostPlan
import leyline.bridge.interaction.ConvokeOrImproviseCostPlanner
import leyline.bridge.interaction.candidateRefs
import leyline.bridge.interaction.shouldInclude
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.ManaColorMapping
import leyline.bridge.types.ManaCostText
import leyline.bridge.types.toCandidateRefs
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/**
 * Owns the cost-payment override surface that routes user decisions through
 * [InteractivePromptBridge] rather than Forge's desktop UI.
 *
 * The cost overrides share a common concern (the user resolving a cost) and
 * distinct wiring: stashed decisions from
 * [TargetingHandler][leyline.match.TargetingHandler], shock-land prompts via
 * [OptionalActionGate], convoke/improvise shard resolution.
 *
 * Three overrides stay on `PlayerController` because they must hand
 * `this: PlayerControllerHuman` to a collaborator:
 *
 * - `getCostDecisionMaker` — constructs `CostDecision` with the controller.
 * - `payManaCost` — hands `this` to `PlaySpellAbility.payManaCost`.
 * - `chooseCardsForCost` — trivial delegation to `TargetingCoordinator`.
 *
 * See [leyline.bridge.forge.PlayerController]'s KDoc for the coordinator pattern.
 */
class CostPaymentCoordinator(
    private val bridge: InteractivePromptBridge,
    private val player: Player,
    private val optionalActionGate: OptionalActionGate,
) {
    private val log = LoggerFactory.getLogger(CostPaymentCoordinator::class.java)

    private var cancelledManaPayment = false
    private var manaPaymentFailed = false

    /** Runs one mana payment; a refusal the player did not cancel is kept for [consumeManaPaymentFailure]. */
    fun withManaPayment(block: () -> Boolean): Boolean {
        val previous = cancelledManaPayment
        cancelledManaPayment = false
        return try {
            block().also { paid -> if (!paid && !cancelledManaPayment) manaPaymentFailed = true }
        } finally {
            cancelledManaPayment = previous
        }
    }

    /** Whether a mana payment failed since the last call. */
    fun consumeManaPaymentFailure(): Boolean = manaPaymentFailed.also { manaPaymentFailed = false }

    /** Return exact cards to Forge; successful mana payment owns their exile. */
    fun chooseCardsToDelve(
        sa: SpellAbility,
        genericAmount: Int,
        grave: CardCollection,
    ): CardCollectionView {
        val eligible = grave.filter { it.canExiledBy(sa, false) }
        val maximum = minOf(genericAmount, eligible.size)
        if (maximum <= 0) return CardCollection.EMPTY
        val request =
            PromptRequest(
                promptType = "choose_cards",
                message = "Choose cards to exile for delve",
                options = eligible.map { it.name },
                min = 0,
                max = maximum,
                defaultIndex = -1,
                candidateRefs = eligible.toCandidateRefs(),
                route = PromptRouteResolver.resolve(PromptSemantic.DelveCost),
                sourceEntityId = sa.hostCard.id,
            )
        val result = bridge.requestOneShotPayCosts(request, eligible)
        cancelledManaPayment = result.cancelled
        return CardCollection(result.handles)
    }

    /**
     * Convoke / improvise — prompt for a subset of untapped cards and map each
     * chosen card to a mana cost shard (colored first in WUBRG order, then
     * generic). Empty result means the player tapped no cards.
     */
    fun chooseCardsForConvokeOrImprovise(
        sa: SpellAbility,
        manaCost: ManaCost,
        untappedCards: CardCollectionView,
        artifacts: Boolean,
        creatures: Boolean,
        maxReduction: Int?,
    ): Map<Card, ManaCostShard> {
        // Leave the cost unpaid after abort so Forge performs its normal rollback.
        if (cancelledManaPayment) return emptyMap()
        val options = untappedCards.map { it.name }
        if (options.isEmpty()) return emptyMap()

        val plan =
            ConvokeOrImproviseCostPlanner.plan(
                optionCount = options.size,
                maxReduction = maxReduction,
                artifacts = artifacts,
                creatures = creatures,
            )
        val request = buildConvokeOrImproviseRequest(sa, manaCost, untappedCards, options, plan)
        val cardList = untappedCards.toList()
        val resolution = bridge.requestManaSourcePayment(request, cardList)
        val selectedCards = resolution.mapNotNull { cardList.getOrNull(it) }
        val exactShards =
            resolution.shards.mapNotNull { selected ->
                val card = cardList.getOrNull(selected.originalOptionIndex) ?: return@mapNotNull null
                val shard = ManaColorMapping.paymentShard(selected.costColor) ?: return@mapNotNull null
                card to shard
            }
        val result =
            if (exactShards.size == selectedCards.size) {
                exactShards.toMap()
            } else if (artifacts) {
                selectedCards
                    .take(manaCost.genericCost)
                    .associateWith { ManaCostShard.GENERIC }
            } else {
                ConvokeShardAssigner
                    .assign(selectedCards, ConvokeShardAssigner.costCounts(manaCost)) { it.color }
                    .toMap()
            }
        val paymentKind = (request.route as? ResolvedPromptRoute.PayCosts)?.descriptor?.manaSourcePayment
        if (paymentKind != null) {
            sa.hostCard?.let { source ->
                bridge.recordFinalManaSourcePayment(
                    FinalManaSourcePaymentValue(
                        kind = paymentKind,
                        sourceForgeCardId = ForgeCardId(source.id),
                        payments =
                            result.map { (card, shard) ->
                                FinalManaSourcePaymentEntryValue(
                                    paymentForgeCardId = ForgeCardId(card.id),
                                    paymentColor = ManaColorMapping.paymentWireColor(shard),
                                )
                            },
                    ),
                )
            }
        }
        return result
    }

    private fun buildConvokeOrImproviseRequest(
        sa: SpellAbility,
        manaCost: ManaCost,
        untappedCards: CardCollectionView,
        options: List<String>,
        plan: ConvokeOrImproviseCostPlan,
    ): PromptRequest {
        val includeManaFields = plan.manaFieldsPolicy.shouldInclude
        val displayedCost = if (includeManaFields) manaCost.toColorCounts() else emptyList()
        val candidateRefs = plan.candidateRefsPolicy.candidateRefs(untappedCards.toCandidateRefs())
        return PromptRequest(
            promptType = "choose_cards",
            message = "Choose cards to tap for ${plan.keyword}",
            options = options,
            min = 0,
            max = plan.maxSelection,
            defaultIndex = 0,
            candidateRefs = candidateRefs,
            route = PromptRouteResolver.resolve(plan.semantic, candidateRefs.isNotEmpty()),
            sourceEntityId = sa.hostCard?.id,
            sourceCardName = sa.hostCard?.name,
            waterbendManaCost = displayedCost,
            waterbendCostString = if (includeManaFields) ManaCostText.clientText(displayedCost) else null,
        )
    }

    /** Automatic mana payment reached from Forge's `PlaySpellAbility` path. */
    fun applyManaToCost(
        toPay: ManaCostBeingPaid,
        ability: SpellAbility,
        matrix: ManaConversionMatrix?,
        effect: Boolean,
    ): Boolean {
        if (cancelledManaPayment) return false
        log.debug("applyManaToCost [AI]: {} for {}", toPay, ability.hostCard?.name)
        val lifePayment = applyHybridManaChoices(toPay) + payHybridPhyrexianWithLifeWhereNeeded(toPay, ability, effect)
        if (lifePayment.amount > 0 && !player.canPayLife(lifePayment.amount, false, ability)) return false
        val previousPolicy = ability.getParam("AIPhyrexianPayment")
        if (lifePayment.explicit) ability.putParam("AIPhyrexianPayment", "Never")
        return try {
            val paid = payAutomaticMana(toPay, ability, matrix, effect)
            if (paid && lifePayment.amount > 0) {
                if (!player.payLife(lifePayment.amount, ability, false)) return false
                repeat(lifePayment.phyrexianCount) { ability.setSpendPhyrexianMana(true) }
            }
            paid
        } finally {
            if (lifePayment.explicit) {
                if (previousPolicy == null) {
                    ability.removeParam("AIPhyrexianPayment")
                } else {
                    ability.putParam("AIPhyrexianPayment", previousPolicy)
                }
            }
        }
    }

    private fun payAutomaticMana(
        toPay: ManaCostBeingPaid,
        ability: SpellAbility,
        matrix: ManaConversionMatrix?,
        effect: Boolean,
    ): Boolean {
        if (player.controller is PlayerControllerAi) {
            return ComputerUtilMana.payManaCost(toPay, ability, player, effect)
        }
        // Under a controlling layer ComputerUtilMana skips the mana conversions Forge already
        // gathered into [matrix] (statics, play options); apply them as the desktop input does.
        val pool = player.manaPool
        val conversion = ManaConversionMatrix().apply { restoreColorReplacements() }
        conversion.applyCardMatrix(pool)
        matrix?.let(pool::applyCardMatrix)
        // ComputerUtilMana requires an AI controller while paying non-mana
        // costs of selected sources. The temporary layer outranks active
        // player-control effects and leaves their controller layers intact.
        player.addController(
            Long.MAX_VALUE,
            player,
            PlayerControllerAi(player.game, player, player.originalLobbyPlayer),
            false,
        )
        return try {
            ComputerUtilMana.payManaCost(toPay, ability, player, effect)
        } finally {
            player.removeController(Long.MAX_VALUE, false)
            pool.restoreColorReplacements()
            pool.applyCardMatrix(conversion)
        }
    }

    private data class LifePayment(
        val amount: Int = 0,
        val phyrexianCount: Int = 0,
        val explicit: Boolean = false,
    ) {
        operator fun plus(other: LifePayment) =
            LifePayment(amount + other.amount, phyrexianCount + other.phyrexianCount, explicit || other.explicit)
    }

    /**
     * A hybrid Phyrexian symbol such as `{G/W/P}` has no player choice. Each is paid with mana of one of
     * its colours while the rest of [toPay] stays payable with mana, and otherwise with 2 life, so
     * automatic payment never spends a source on it that another symbol needs.
     */
    private fun payHybridPhyrexianWithLifeWhereNeeded(
        toPay: ManaCostBeingPaid,
        ability: SpellAbility,
        effect: Boolean,
    ): LifePayment {
        val shards = toPay.getUnpaidShards().filter { it.isPhyrexian && !it.isMonoColor }
        if (shards.isEmpty()) return LifePayment()
        var paidWithLife = 0
        for (shard in shards) {
            if (ActionManaCosts.canPayWithManaOnly(ManaCostBeingPaid(toPay), ability, player, effect)) break
            toPay.decreaseShard(shard, 1)
            paidWithLife++
        }
        return LifePayment(paidWithLife * 2, paidWithLife, explicit = true)
    }

    private fun applyHybridManaChoices(toPay: ManaCostBeingPaid): LifePayment {
        val choices = bridge.journal.consumeHybridManaStash() ?: return LifePayment()
        val lifeForBlack = player.hasKeyword("PayLifeInsteadOf:B")
        val shards =
            toPay.getUnpaidShards().filter {
                it.isOr2Generic || it.isPhyrexian && it.isMonoColor || (it == ManaCostShard.BLACK && lifeForBlack)
            }
        var life = 0
        var phyrexianCount = 0
        for ((index, shard) in shards.withIndex()) {
            val coloredChoice = colorForTwoGenericShard(shard) ?: ManaColorMapping.paymentWireColor(shard)
            val choice = choices.getOrNull(index) ?: coloredChoice
            toPay.decreaseShard(shard, 1)
            when {
                choice == ManaColor.Phyrexian_afc9 && (shard.isPhyrexian || lifeForBlack && shard == ManaCostShard.BLACK) -> {
                    life += 2
                    if (shard.isPhyrexian) phyrexianCount++
                }
                choice == ManaColor.TwoGeneric && shard.isOr2Generic -> toPay.increaseGenericMana(2)
                else -> monoColorShard(choice)?.let { toPay.increaseShard(it, 1) }
            }
        }
        return LifePayment(life, phyrexianCount, shards.any { it.isPhyrexian || lifeForBlack && it == ManaCostShard.BLACK })
    }

    private fun colorForTwoGenericShard(shard: ManaCostShard): ManaColor? {
        if (!shard.isMonoColor) return null
        return when {
            shard.isWhite -> ManaColor.White_afc9
            shard.isBlue -> ManaColor.Blue_afc9
            shard.isBlack -> ManaColor.Black_afc9
            shard.isRed -> ManaColor.Red_afc9
            shard.isGreen -> ManaColor.Green_afc9
            else -> null
        }
    }

    private fun monoColorShard(color: ManaColor): ManaCostShard? =
        when {
            color == ManaColor.White_afc9 -> ManaCostShard.WHITE
            color == ManaColor.Blue_afc9 -> ManaCostShard.BLUE
            color == ManaColor.Black_afc9 -> ManaCostShard.BLACK
            color == ManaColor.Red_afc9 -> ManaCostShard.RED
            color == ManaColor.Green_afc9 -> ManaCostShard.GREEN
            else -> null
        }

    /**
     * Bounds ordinary finite payments using copied complete Forge costs. If the
     * probe budget stays payable, retain Forge's maximum: free or heavily reduced
     * repeats must not become a rules limit. Final payment remains authoritative.
     */
    internal fun repeatableKeywordMaximum(
        sa: SpellAbility,
        repeatedCost: Cost,
        maximum: Int,
    ): Int {
        val accumulated = sa.payCosts.copy()
        for (count in 1..maximum.coerceAtMost(99)) {
            accumulated.add(repeatedCost)
            val candidate = sa.copyWithDefinedCost(accumulated.copy())
            val payable =
                ActionManaCosts.preservingPaymentProbeState(candidate, player) {
                    NonInteractiveScope.bestEffort {
                        ComputerUtilMana.canPayManaCost(candidate, player, 0, candidate.isTrigger) &&
                            CostPayment.canPayAdditionalCosts(candidate.payCosts, candidate, candidate.isTrigger, player)
                    }
                }
            if (!payable) {
                return count - 1
            }
        }
        return maximum
    }

    /**
     * Binary keyword-cost prompt (max == 1, e.g. Offspring's "pay the
     * additional cost?"). When [keywordName] is supplied and a CTO-side
     * decision is already stashed by the deferred cast-cost interaction handler
     * when the player picked from the cost modal, use it — that's the path
     * that lets the client render a proper CastingTimeOptionsReq instead of a bare
     * confirm prompt. Fall back to the confirm prompt only when no CTO was
     * sent for this keyword (legacy / dev-harness paths).
     */

    fun chooseKeywordCostBinary(
        prompt: String,
        keywordName: String? = null,
    ): Int {
        val stashedAnswer = resolveKeywordCostFromStash(bridge, keywordName)
        if (stashedAnswer != null) {
            log.info("chooseKeywordCostBinary: using stashed decision for keyword={} → {}", keywordName, stashedAnswer == 1)
            return stashedAnswer
        }
        val request =
            PromptRequest(
                promptType = "confirm",
                message = prompt,
                options = listOf("Yes", "No"),
                min = 1,
                max = 1,
                defaultIndex = 0,
            )
        val indices = bridge.requestChoice(request)
        return if (indices.firstOrNull() == 0) 1 else 0
    }

    /**
     * Optional cost resolution (kicker, buyback, flashback, cycling, warp,
     * Madness alt-cost). Reads the stashed decision from [leyline.bridge.handoff.PromptJournal]
     * after the client responded to `CastingTimeOptionsReq`. Without a recorded
     * choice, decline optional costs, including casts offered during resolution.
     */
    fun chooseOptionalCosts(
        chosenSa: SpellAbility,
        optionalCosts: MutableList<OptionalCostValue>,
    ): MutableList<OptionalCostValue> {
        val stashed = consumeStashFor(bridge)
        if (stashed != null) {
            val chosen = stashed.mapNotNull { optionalCosts.getOrNull(it) }.toMutableList()
            log.info(
                "chooseOptionalCosts: using stashed decision — chose {} of {} for {}",
                chosen.size,
                optionalCosts.size,
                chosenSa.hostCard?.name,
            )
            return chosen
        }
        log.info("chooseOptionalCosts: declining {} unchosen optional costs for {}", optionalCosts.size, chosenSa.hostCard?.name)
        return mutableListOf()
    }

    /**
     * Optional life payment. ETB land replacements receive the linked-entry
     * lifecycle; other single-part life costs keep the generic prompt shape.
     */
    fun payOptionalLife(
        lifePart: CostPayLife,
        sa: SpellAbility,
        etbLandReplacement: Boolean,
    ): Boolean {
        val amount = lifePart.getAbilityAmount(sa)
        val hostCard = sa.hostCard
        log.info("payCostToPreventEffect: optional PayLife<{}> for {}", amount, hostCard?.name)
        // Decline on timeout — land enters tapped, which is the safe outcome.
        val accepted =
            optionalActionGate.await(
                hostCard = hostCard,
                defaultOnTimeout = false,
                logContext = "payCostToPreventEffect",
                customPromptId =
                    leyline.game.mapping.PromptIds.SHOCK_LAND_ETB
                        .takeIf { etbLandReplacement },
                etbPayLifeReplacement = etbLandReplacement,
            )
        if (accepted) player.payLife(amount, sa, true)
        return accepted
    }

    /**
     * Optional single-part mana cost. Yes/No via [OptionalActionGate]; on
     * accept, drain mana through the shared auto-pay path. Decline on timeout.
     *
     * Payer is `[player]` (the controller whose [PlayerController] Forge
     * dispatches `payCostToPreventEffect` on), NOT `sa.activatingPlayer`.
     */
    fun payOptionalManaCost(
        cost: Cost,
        sa: SpellAbility,
        context: String,
    ): Boolean {
        val hostCard = sa.hostCard
        log.info(
            "payCostToPreventEffect: optional mana cost {} for {} (payer seat={}, context={})",
            cost,
            hostCard?.name,
            player.lobbyPlayer?.name,
            context,
        )
        val accepted =
            optionalActionGate.await(
                hostCard = hostCard,
                defaultOnTimeout = false,
                logContext = "payCostToPreventEffect:$context",
            )
        if (!accepted) return false

        val manaPart = cost.costParts.firstOrNull { it is CostPartMana } as? CostPartMana
        if (manaPart == null) {
            log.warn("Optional mana cost accepted but no CostPartMana in cost {} — declining", cost)
            return false
        }
        val toPay = ManaCostBeingPaid(manaPart.mana)
        // Effect payments gather static conversions themselves, as PlaySpellAbility.payManaCost does.
        val matrix = ManaConversionMatrix().apply { restoreColorReplacements() }
        StaticAbilityManaConvert.manaConvert(matrix, player, hostCard, null)
        val paid = applyManaToCost(toPay, sa, matrix, effect = true)
        if (!paid) {
            log.warn("Optional mana cost: auto-tap could not pay {} for {}", cost, hostCard?.name)
        }
        return paid
    }

    private fun ManaCost.toColorCounts(): List<Pair<ManaColor, Int>> = ManaColorMapping.deriveWubrgCostWithGenericFirst(this)

    companion object {
        /** Drain the optional cost stash from [bridge]'s journal, or null if none recorded. */
        fun consumeStashFor(bridge: InteractivePromptBridge): List<Int>? = bridge.journal.consumeOptionalCostStash()

        /**
         * Resolve a binary keyword-cost decision from [bridge]'s journal stash.
         * Returns 1 (pay) or 0 (decline) when a decision is stashed for
         * [keywordName]. Returns null when [keywordName] is null OR no
         * decision is stashed for it — caller should fall back to a confirm
         * prompt. Pure function, no side effects.
         */
        fun resolveKeywordCostFromStash(
            bridge: InteractivePromptBridge,
            keywordName: String?,
        ): Int? {
            if (keywordName == null) return null
            val cached = bridge.journal.peekKeywordCostDecision(keywordName) ?: return null
            return if (cached) 1 else 0
        }
    }
}

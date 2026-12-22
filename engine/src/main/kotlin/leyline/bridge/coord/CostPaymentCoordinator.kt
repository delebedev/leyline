package leyline.bridge.coord

import forge.ai.ComputerUtilMana
import forge.ai.PlayerControllerAi
import forge.card.mana.ManaCost
import forge.card.mana.ManaCostShard
import forge.game.ability.AbilityUtils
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
import leyline.bridge.coord.HybridManaChoices.LifePayment
import leyline.bridge.handoff.FinalManaSourcePaymentEntryValue
import leyline.bridge.handoff.FinalManaSourcePaymentValue
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.handoff.ModalCastCancelledException
import leyline.bridge.handoff.OptionalActionGate
import leyline.bridge.handoff.OptionalActionPrompt
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.PromptRouteResolver
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.interaction.ConvokeOrImproviseCostPlan
import leyline.bridge.interaction.ConvokeOrImproviseCostPlanner
import leyline.bridge.interaction.OptionalActionPrompts
import leyline.bridge.interaction.candidateRefs
import leyline.bridge.interaction.shouldInclude
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.ManaColorMapping
import leyline.bridge.types.ManaCostText
import leyline.bridge.types.toCandidateRefs
import org.slf4j.LoggerFactory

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
    private var combatManaPayment: SpellAbility? = null

    /** Tracks the plain-mana combat ability across Forge's nested payment callbacks. */
    fun withCombatManaPayment(
        ability: SpellAbility,
        block: () -> Boolean,
    ): Boolean {
        val previous = combatManaPayment
        combatManaPayment = ability
        return try {
            block()
        } finally {
            combatManaPayment = previous
        }
    }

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
     * chosen card to a mana cost shard. Each card pays the symbol the payment
     * window assigned it with Forge's `ComputerUtilMana.getConvokeOrImproviseFromList`
     * (coloured and hybrid symbols by maximum matching, then generic). When the
     * window gives no exact assignment, the same Forge function assigns the
     * chosen cards. Empty result means the player tapped no cards.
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
        val resolution = bridge.requestManaSourcePayment(request, cardList, sa)
        val selectedCards = resolution.optionIndices.mapNotNull { cardList.getOrNull(it) }
        val exactShards =
            resolution.shards.mapNotNull { selected ->
                val shard = ManaColorMapping.shardForRequirement(selected.costColors) ?: return@mapNotNull null
                cardList.getOrNull(selected.originalOptionIndex)?.let { it to shard }
            }
        val result =
            if (exactShards.size == selectedCards.size) {
                exactShards.toMap()
            } else {
                ComputerUtilMana.getConvokeOrImproviseFromList(manaCost, selectedCards.toMutableList(), artifacts, creatures)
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
                                    paymentColor = ManaColorMapping.paymentWireColor(shard, card.color),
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
        val displayedCost = if (includeManaFields) ManaColorMapping.paymentShardCounts(manaCost) else emptyList()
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
        // The player chose mana for every symbol not paid with life above.
        if (lifePayment.explicit) toPay.isPayWithManaOnly = true
        return payManaThenLife(toPay, ability, matrix, effect, lifePayment)
    }

    private fun payManaThenLife(
        toPay: ManaCostBeingPaid,
        ability: SpellAbility,
        matrix: ManaConversionMatrix?,
        effect: Boolean,
        lifePayment: LifePayment,
    ): Boolean {
        val paid = payAutomaticMana(toPay, ability, matrix, effect)
        if (paid && lifePayment.amount > 0) {
            if (!player.payLife(lifePayment.amount, ability, false)) return false
            repeat(lifePayment.phyrexianCount) { ability.setSpendPhyrexianMana(true) }
        }
        return paid
    }

    private fun payAutomaticMana(
        toPay: ManaCostBeingPaid,
        ability: SpellAbility,
        matrix: ManaConversionMatrix?,
        effect: Boolean,
    ): Boolean {
        fun pay(): Boolean {
            // A failed combat payment may already have activated a mana ability.
            // Probe the exact adjusted cost with the same conversion matrix first.
            if (ability === combatManaPayment) {
                val payable =
                    ActionManaCosts.preservingPaymentProbeState(ability, player) {
                        NonInteractiveScope.bestEffort {
                            ComputerUtilMana.canPayManaCost(toPay, ability, player, effect)
                        }
                    }
                if (!payable) return false
            }
            return ComputerUtilMana.payManaCost(toPay, ability, player, effect)
        }
        if (player.controller is PlayerControllerAi) return pay()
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
            pay()
        } finally {
            player.removeController(Long.MAX_VALUE, false)
            pool.restoreColorReplacements()
            pool.applyCardMatrix(conversion)
        }
    }

    /** See [ActionManaCosts.payHybridPhyrexianWithLifeWhereNeeded]; the offered solution plans the same way. */
    private fun payHybridPhyrexianWithLifeWhereNeeded(
        toPay: ManaCostBeingPaid,
        ability: SpellAbility,
        effect: Boolean,
    ): LifePayment {
        val paidWithLife =
            ActionManaCosts.payHybridPhyrexianWithLifeWhereNeeded(toPay, ability, player, effect) ?: return LifePayment()
        return LifePayment(paidWithLife * 2, paidWithLife, explicit = true)
    }

    private fun applyHybridManaChoices(toPay: ManaCostBeingPaid): LifePayment {
        val choices = bridge.journal.consumeHybridManaStash() ?: return LifePayment()
        return HybridManaChoices.apply(toPay, choices, player.hasKeyword("PayLifeInsteadOf:B"))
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
     * after the client responded to `CastingTimeOptionsReq`. A spell cast while
     * another spell or ability resolves (cascade, discover, "you may cast") has no
     * recorded choice and asks here; cancelling that request withdraws the cast,
     * as declining the offer to cast would. Otherwise decline the optional costs.
     */
    fun chooseOptionalCosts(
        chosenSa: SpellAbility,
        optionalCosts: MutableList<OptionalCostValue>,
    ): MutableList<OptionalCostValue> {
        val stashed = consumeStashFor(bridge)
        // A choice stashed at priority belongs to a cast from priority, never to this one.
        if (player.game.stack.isResolving) {
            val result = bridge.resolutionCastCosts.request(chosenSa, optionalCosts)
            if (result.cancelled) throw ModalCastCancelledException()
            result.additionalCostGrpId?.let(bridge.journal.activeCast::chooseAdditionalCost)
            return result.chosenIndices.map(optionalCosts::get).toMutableList()
        }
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
                prompt =
                    if (etbLandReplacement) {
                        OptionalActionPrompt(leyline.game.mapping.PromptIds.SHOCK_LAND_ETB)
                    } else {
                        OptionalActionPrompts.forCost(lifePart, sa, player)
                    },
                etbPayLifeReplacement = etbLandReplacement,
            )
        if (accepted) player.payLife(amount, sa, true)
        return accepted
    }

    /**
     * Optional single-part mana cost, asked as a payment [player] may decline; on
     * payment, drain mana through the shared auto-pay path. Decline on timeout.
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
        val manaPart = cost.costParts.firstOrNull { it is CostPartMana } as? CostPartMana
        if (manaPart == null) {
            log.warn("Optional mana cost has no CostPartMana in cost {} — declining", cost)
            return false
        }
        if (!requestOptionalManaPayment(manaPart, sa)) return false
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

    /**
     * Asks [player] for an optional mana payment while [sa] resolves: a mana-payment request they may decline,
     * with no yes-or-no question first. True when they pay; mana they made in the window floats for the payment.
     * A request nobody answers declines, as the yes-or-no question it replaces did.
     */
    fun requestOptionalManaPayment(
        part: CostPartMana,
        sa: SpellAbility,
    ): Boolean {
        val shards = ManaColorMapping.paymentShardCounts(amountToPay(part, sa))
        val request =
            PromptRequest(
                promptType = "optional_mana_payment",
                message = "Pay ${part.mana}",
                options = listOf("Pay", "Don't pay"),
                min = 0,
                max = 0,
                defaultIndex = 1,
                route = PromptRouteResolver.resolve(PromptSemantic.OptionalManaPayment),
                sourceEntityId = sa.hostCard?.id,
                sourceCardName = sa.hostCard?.name,
                waterbendManaCost = shards,
                waterbendCostString = ManaCostText.clientText(shards),
            )
        return !bridge.requestManaSourcePayment(request, emptyList(), sa, player).declined
    }

    /** [part]'s mana with X at the value Forge pays it at, as `PlaySpellAbility.payManaCost` sets it. */
    private fun amountToPay(
        part: CostPartMana,
        sa: SpellAbility,
    ): ManaCost {
        if (part.amountOfX == 0) return part.mana
        val xInCard = sa.getParamOrDefault("XAlternative", sa.getSVar("X"))
        val x =
            if (xInCard != "Count\$xPaid") AbilityUtils.calculateAmount(sa.hostCard, xInCard, sa) else sa.xManaCostPaid ?: return part.mana
        return ManaCostBeingPaid(part.mana).apply { setXManaCostPaid(x, sa.xColor) }.toManaCost()
    }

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

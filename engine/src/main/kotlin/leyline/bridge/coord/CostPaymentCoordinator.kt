package leyline.bridge.coord

import forge.ai.ComputerUtilMana
import forge.card.mana.ManaCost
import forge.card.mana.ManaCostShard
import forge.game.ability.AbilityUtils
import forge.game.card.Card
import forge.game.card.CardCollection
import forge.game.card.CardCollectionView
import forge.game.cost.Cost
import forge.game.cost.CostPart
import forge.game.cost.CostPartMana
import forge.game.cost.CostPayLife
import forge.game.cost.CostPayment
import forge.game.cost.ICostVisitor
import forge.game.cost.PaymentDecision
import forge.game.mana.ManaConversionMatrix
import forge.game.mana.ManaCostBeingPaid
import forge.game.player.Player
import forge.game.spellability.OptionalCostValue
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbility
import forge.game.zone.ZoneType
import leyline.bridge.AutomaticPayer
import leyline.bridge.handoff.FinalManaSourcePaymentEntryValue
import leyline.bridge.handoff.FinalManaSourcePaymentValue
import leyline.bridge.handoff.HybridManaAnswer
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.handoff.ModalCastCancelledException
import leyline.bridge.handoff.OptionalActionGate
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
 * distinct wiring: choices from deferred cast responses, shock-land prompts via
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
    private var manaOnlyPayment: SpellAbility? = null
    private var symbolLife: SymbolLifePart? = null

    /** Life chosen for mana symbols, paid after [parts] so that declining one of them gives everything back. */
    private class SymbolLifePart(
        val parts: List<CostPart>,
    ) : CostPart() {
        var owed = 0

        private fun asCost() = CostPayLife(owed.toString(), null)

        override fun canPay(
            ability: SpellAbility,
            payer: Player,
            effect: Boolean,
        ): Boolean = asCost().canPay(ability, payer, effect)

        override fun <T> accept(visitor: ICostVisitor<T>): T = visitor.visit(asCost())

        override fun toString(): String = asCost().toString()

        override fun payAsDecided(
            payer: Player,
            decision: PaymentDecision,
            ability: SpellAbility,
            effect: Boolean,
        ): Boolean {
            // Forge records only the last life payment; cards such as Verrak read all the life paid to activate.
            val named = ability.amountLifePaid
            val paid = asCost().payAsDecided(payer, decision, ability, effect)
            ability.setPaidLife(if (paid) named + owed else named)
            return paid
        }
    }

    /** Forge's order for [parts], with room after them for the life that answered mana symbols may ask for. */
    fun orderCosts(parts: List<CostPart>): List<CostPart> {
        if (!bridge.journal.hasHybridManaStash()) return parts
        val life = SymbolLifePart(parts)
        symbolLife = life
        return parts + life
    }

    private class AttackManaPayment(
        val ability: SpellAbility,
        val source: StaticAbility?,
        var refundTaps: List<Card> = emptyList(),
    )

    private var attackManaPayment: AttackManaPayment? = null

    fun isAttackManaPayment(ability: SpellAbility): Boolean = attackManaPayment?.ability === ability

    fun withAttackManaPayment(
        ability: SpellAbility,
        source: StaticAbility?,
        pay: () -> Boolean,
    ): Boolean {
        val previous = attackManaPayment
        val payment = AttackManaPayment(ability, source)
        val tappedLandBefore = player.hasTappedLandForManaThisTurn()
        attackManaPayment = payment
        return try {
            val paid = pay()
            // Forge has finished attempting the refund. Preserve turn history if any tap still stands.
            if (!paid &&
                !tappedLandBefore &&
                payment.refundTaps.isNotEmpty() &&
                payment.refundTaps.all { it.isInPlay && !it.isTapped }
            ) {
                player.setTappedLandForManaThisTurn(false)
            }
            paid
        } finally {
            attackManaPayment = previous
        }
    }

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

    /** Resolve announced shards before Forge adjusts the cost; commit life only after the other costs are paid. */
    fun withManaPayment(
        manaCost: ManaCost,
        part: CostPartMana,
        ability: SpellAbility,
        pay: (ManaCost) -> Boolean,
    ): Boolean {
        val previous = cancelledManaPayment
        val previousManaOnly = manaOnlyPayment
        cancelledManaPayment = false
        return try {
            val choices = bridge.journal.consumeHybridManaStash()
            val paid = if (choices == null) pay(manaCost) else payChosenMana(manaCost, part, ability, choices, pay)
            if (!paid && !cancelledManaPayment) recordManaPaymentFailure()
            paid
        } finally {
            cancelledManaPayment = previous
            manaOnlyPayment = previousManaOnly
        }
    }

    private fun payChosenMana(
        manaCost: ManaCost,
        part: CostPartMana,
        ability: SpellAbility,
        choices: List<HybridManaAnswer>,
        pay: (ManaCost) -> Boolean,
    ): Boolean {
        // Paying may activate mana abilities, which order costs of their own.
        val lifePart = symbolLife
        symbolLife = null
        val chosenCost = ManaCostBeingPaid(manaCost)
        val life = HybridManaChoices.apply(chosenCost, choices, player.hasKeyword("PayLifeInsteadOf:B")) ?: return false
        if (!HybridManaChoices.canPayLife(ability, player, life.amount)) return false
        if (life.explicit) manaOnlyPayment = ability
        val chosenMana = chosenCost.toManaCost()
        if (!pay(if (chosenMana.isNoCost) ManaCost.ZERO else chosenMana)) return false
        // The mana may have cost life. Stop before a sacrifice or discard that could not be given back.
        if (!HybridManaChoices.canPayLife(ability, player, life.amount)) return false
        val later = lifePart?.takeIf { it.parts.any { other -> other === part } }
        when {
            life.amount == 0 -> Unit
            later != null -> later.owed = life.amount
            !player.payLife(life.amount, ability, false) -> return false
        }
        repeat(life.phyrexianCount) { ability.setSpendPhyrexianMana(true) }
        return true
    }

    /** The announced cost or an attempted mana payment could not be paid. */
    fun recordManaPaymentFailure() {
        manaPaymentFailed = true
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
        cancelledManaPayment = resolution.cancelled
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
        attackManaPayment?.takeIf { it.ability === ability }?.let { payment ->
            return payAttackMana(toPay, matrix, payment)
        }
        if (cancelledManaPayment) return false
        log.debug("applyManaToCost [AI]: {} for {}", toPay, ability.hostCard?.name)
        if (ability === manaOnlyPayment) toPay.isPayWithManaOnly = true
        // A mana ability activated during a payment cannot tap a permanent already chosen for that payment.
        val chosen =
            bridge.runtimeBindings.manaSourcePayment
                ?.chosenPermanents()
                .orEmpty()
        if (chosen.isNotEmpty()) {
            player.getCardsIn(ZoneType.Battlefield).filter { it.id in chosen }.forEach(toPay::addTappedToReduce)
        }
        return payAutomaticMana(toPay, ability, matrix, effect)
    }

    private fun payAttackMana(
        toPay: ManaCostBeingPaid,
        matrix: ManaConversionMatrix?,
        payment: AttackManaPayment,
    ): Boolean {
        val ability = payment.ability
        val source = payment.source
        val shards = ManaColorMapping.paymentShardCounts(toPay.toManaCost())
        val request =
            PromptRequest(
                promptType = "attack_mana_payment",
                message = "Pay attack cost",
                options = listOf("Pay", "Cancel"),
                min = 0,
                max = 0,
                route = PromptRouteResolver.resolve(PromptSemantic.AttackManaPayment),
                sourceEntityId = source?.hostCard?.id,
                attackTaxAbilityDefinitionId = source?.definitionId,
                waterbendManaCost = shards,
                waterbendCostString = ManaCostText.clientText(shards),
            )
        val cancelled = bridge.requestManaSourcePayment(request, emptyList(), ability, player).cancelled
        val paid =
            !cancelled &&
                AutomaticPayer.converting(player, matrix) {
                    // The window already ran the chosen abilities; commit from the pool only.
                    player.manaPool.payManaCostFromPool(toPay, ability, false, ability.payingMana)
                }
        if (!paid) {
            val activations = ability.payingManaAbilities
            if (activations.any { it.hostCard.isLand } &&
                activations.all { it.isUndoable && it.payCosts.hasTapCost() && it.hostCard.isTapped }
            ) {
                payment.refundTaps = activations.map { it.hostCard }
            }
        }
        return paid
    }

    private fun payAutomaticMana(
        toPay: ManaCostBeingPaid,
        ability: SpellAbility,
        matrix: ManaConversionMatrix?,
        effect: Boolean,
    ): Boolean =
        AutomaticPayer.pay(player, matrix) {
            // A failed combat payment may already have activated a mana ability.
            // Probe the exact adjusted cost with the same conversion matrix first.
            val payable =
                ability !== combatManaPayment ||
                    AutomaticPayer.ask(ability, player) { ComputerUtilMana.canPayManaCost(toPay, ability, player, effect) }
            payable && ComputerUtilMana.payManaCost(toPay, ability, player, effect)
        }

    /** The most generic mana, up to [max], that [player] can pay now for the spell [sa] of another player. */
    fun payableGenericMana(
        sa: SpellAbility,
        max: Int,
    ): Int =
        (max downTo 1).firstOrNull { amount ->
            AutomaticPayer.ask(sa, player) { ComputerUtilMana.canPayManaCost(genericMana(amount), sa, player, true) }
        } ?: 0

    fun payGenericMana(
        sa: SpellAbility,
        amount: Int,
    ): Boolean = AutomaticPayer.pay(player, null) { ComputerUtilMana.payManaCost(genericMana(amount), sa, player, true) }

    private fun genericMana(amount: Int) = ManaCostBeingPaid(ManaCost.get(amount))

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
                AutomaticPayer.ask(candidate, player) {
                    ComputerUtilMana.canPayManaCost(candidate, player, 0, candidate.isTrigger) &&
                        CostPayment.canPayAdditionalCosts(candidate.payCosts, candidate, candidate.isTrigger, player)
                }
            if (!payable) {
                return count - 1
            }
        }
        return maximum
    }

    /** Reuse this cast's answered keyword row, or ask when Forge reaches the cost without one. */
    fun chooseKeywordCostBinary(
        prompt: String,
        keywordName: String? = null,
    ): Int {
        val answer = keywordName?.let(bridge.journal.activeCast::keywordCostAnswer)
        if (answer != null) return if (answer) 1 else 0
        val request =
            PromptRequest(
                promptType = "confirm",
                message = prompt,
                options = listOf("Yes", "No"),
                min = 1,
                max = 1,
                defaultIndex = 1, // No optional payment without an affirmative answer.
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
     * Optional life payment, asked by its amount. [etbLandReplacement] adds the
     * linked-entry lifecycle: the replacement row and the preview of the entering land.
     */
    fun payOptionalLife(
        lifePart: CostPayLife,
        sa: SpellAbility,
        etbLandReplacement: Boolean,
    ): Boolean {
        if (!lifePart.canPay(sa, player, true)) return false
        val amount = lifePart.getAbilityAmount(sa)
        val hostCard = sa.hostCard
        log.info("payCostToPreventEffect: optional PayLife<{}> for {}", amount, hostCard?.name)
        // Decline on timeout — land enters tapped, which is the safe outcome.
        val accepted =
            optionalActionGate.await(
                hostCard = hostCard,
                defaultOnTimeout = false,
                logContext = "payCostToPreventEffect",
                prompt = OptionalActionPrompts.forCost(lifePart, sa, player),
                etbPayLifeReplacement = etbLandReplacement,
            )
        return accepted && player.payLife(amount, sa, true)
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
        val paid = applyManaToCost(toPay, sa, AutomaticPayer.conversions(sa, player), effect = true)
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
    ): Boolean = requestOptionalMana(amountToPay(part, sa), sa, stackAbilityId = null)

    /**
     * Asks [player] for the optional mana cost of the trigger [sa], which resolves as [stackAbilityId].
     * [toPay] is the cost Forge is about to pay, with X and cost changes applied.
     */
    fun requestOwnManaCost(
        toPay: ManaCostBeingPaid,
        sa: SpellAbility,
        stackAbilityId: Int,
    ): Boolean =
        requestOptionalMana(toPay.toManaCost(), sa, stackAbilityId).also { pays ->
            // A declined payment is a choice, not a failed one.
            if (!pays) cancelledManaPayment = true
        }

    private fun requestOptionalMana(
        cost: ManaCost,
        sa: SpellAbility,
        stackAbilityId: Int?,
    ): Boolean {
        val shards = ManaColorMapping.paymentShardCounts(cost)
        val request =
            PromptRequest(
                promptType = "optional_mana_payment",
                message = "Pay $cost",
                options = listOf("Pay", "Don't pay"),
                min = 0,
                max = 0,
                defaultIndex = 1,
                route = PromptRouteResolver.resolve(PromptSemantic.OptionalManaPayment),
                sourceEntityId = sa.hostCard?.id,
                sourceCardName = sa.hostCard?.name,
                waterbendManaCost = shards,
                waterbendCostString = ManaCostText.clientText(shards),
                manaPaymentStackAbilityId = stackAbilityId,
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
    }
}

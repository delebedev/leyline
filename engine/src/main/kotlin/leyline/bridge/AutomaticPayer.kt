package leyline.bridge

import forge.ai.ComputerUtilMana
import forge.ai.PlayerControllerAi
import forge.card.mana.ManaCost
import forge.card.mana.ManaCostShard
import forge.game.card.Card
import forge.game.card.CardCollection
import forge.game.card.CardCollectionView
import forge.game.cost.CostPayment
import forge.game.mana.ManaConversionMatrix
import forge.game.mana.ManaCostBeingPaid
import forge.game.player.Player
import forge.game.player.PlayerActionConfirmMode
import forge.game.player.PlayerController
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbility
import forge.game.staticability.StaticAbilityManaConvert
import forge.util.collect.FCollectionView

/**
 * The controller Forge's automatic mana payment runs under, for the payment itself ([pay]) and for
 * every question whose answer must match it: is this payable, which sources does it tap ([ask]).
 *
 * Forge's planner reads the payer's controller. It keeps the cards a payment has already committed in
 * the AI controller's memory and lets that controller choose what a source sacrifices or discards, so
 * the same board gives another answer without one. Forge's desktop client layers a temporary AI
 * controller around both its plan and its payment (`InputPayMana.runAsAi`); this does the same.
 *
 * `Player.isAI` reads the player's own controller, not the layer, so what Forge refuses only on an AI's
 * behalf (life down to 0, a card's `AIPhyrexianPayment`, reserved mana) stays open to a human player.
 */
internal object AutomaticPayer {
    /**
     * Above every player-control effect, whose layers stay as they are. A payment or question inside
     * another one keeps the outer layer.
     */
    private const val LAYER = Long.MAX_VALUE

    /**
     * Answers [question] about [sa]'s mana payment and leaves no payment state behind. Choices that lower
     * the cost (Delve, Convoke, Offering) are Leyline's best-effort ones, not the AI's.
     */
    fun <T> ask(
        sa: SpellAbility,
        player: Player,
        question: () -> T,
    ): T =
        ActionManaCosts.preservingPaymentProbeState(sa, player) {
            NonInteractiveScope.bestEffort {
                val own = player.controller
                if (own is PlayerControllerAi) {
                    question()
                } else {
                    // Forge works out the mana conversions itself only while no player is named as controlling
                    // the payer, and nothing has gathered them for a question.
                    layered(player, null, Questioned(player, own), question)
                }
            }
        }

    /**
     * Whether Forge can pay [cost] of [sa] with floating mana and mana abilities, without a {T} ability of the
     * [tapped] cards. Those are still untapped in Forge, but the payment taps them before the mana is paid.
     */
    fun manaPays(
        cost: ManaCost,
        sa: SpellAbility,
        payer: Player,
        tapped: Collection<Card>,
    ): Boolean {
        val rest = ManaCostBeingPaid(cost)
        tapped.forEach(rest::addTappedToReduce)
        return ActionManaCosts.affordabilityProbe(
            probe = { ask(sa, payer) { ComputerUtilMana.canPayManaCost(rest, sa, payer, false) } },
            fallback = { false },
        )
    }

    /**
     * Runs a real payment. Forge has already gathered its mana conversions into [matrix] (statics, play
     * options, a conversion the player accepted); they apply here as the desktop input applies them.
     */
    fun <T> pay(
        player: Player,
        matrix: ManaConversionMatrix?,
        payment: () -> T,
    ): T {
        if (player.controller is PlayerControllerAi) return payment()
        return converting(player, matrix) {
            layered(player, player, PlayerControllerAi(player.game, player, player.originalLobbyPlayer), payment)
        }
    }

    /** Runs [block] with [matrix] added to the mana conversions of [player]'s pool. */
    fun <T> converting(
        player: Player,
        matrix: ManaConversionMatrix?,
        block: () -> T,
    ): T =
        keepingConversions(player) {
            matrix?.let(player.manaPool::applyCardMatrix)
            block()
        }

    /** Runs [block], which may change the mana conversions of [player]'s pool, and puts back those from before. */
    fun <T> keepingConversions(
        player: Player,
        block: () -> T,
    ): T {
        val pool = player.manaPool
        val conversion = ManaConversionMatrix().apply { restoreColorReplacements() }
        conversion.applyCardMatrix(pool)
        return try {
            block()
        } finally {
            pool.restoreColorReplacements()
            pool.applyCardMatrix(conversion)
        }
    }

    /**
     * The mana conversions that hold while [player] pays for [sa]: those Forge gathered for [sa]'s own cost
     * while it pays that, else the statics for a cost its effect asks for, as `PlaySpellAbility.payManaCost`
     * gathers them.
     */
    fun conversions(
        sa: SpellAbility,
        player: Player,
    ): ManaConversionMatrix =
        ownCostPayment(sa)
            ?: ManaConversionMatrix().apply {
                restoreColorReplacements()
                StaticAbilityManaConvert.manaConvert(this, player, sa.hostCard, null)
            }

    /** The payment of [sa]'s own cost, when that is what Forge is paying now. */
    fun ownCostPayment(sa: SpellAbility): CostPayment? =
        sa.hostCard.game.costPaymentStack
            .peek()
            ?.payment
            ?.takeIf { it.ability === sa && it.cost === sa.payCosts }

    private fun <T> layered(
        player: Player,
        controlledBy: Player?,
        controller: PlayerControllerAi,
        block: () -> T,
    ): T {
        player.addController(LAYER, controlledBy, controller, false)
        return try {
            block()
        } finally {
            player.removeController(LAYER, false)
        }
    }

    /** Leaves the choices cost adjustment asks for to [own], which answers them from the [NonInteractiveScope]. */
    private class Questioned(
        player: Player,
        private val own: PlayerController,
    ) : PlayerControllerAi(player.game, player, player.originalLobbyPlayer) {
        override fun chooseCardsForConvokeOrImprovise(
            sa: SpellAbility,
            manaCost: ManaCost,
            untappedCards: CardCollectionView,
            artifacts: Boolean,
            creatures: Boolean,
            maxReduction: Int?,
        ): Map<Card, ManaCostShard> {
            // A {T} in the cost taps the source before its mana is paid, so the source can't also waterbend.
            val available =
                if (sa.payCosts?.hasTapCost() == true) {
                    CardCollection(untappedCards).apply { remove(sa.hostCard) }
                } else {
                    untappedCards
                }
            return own.chooseCardsForConvokeOrImprovise(sa, manaCost, available, artifacts, creatures, maxReduction)
        }

        override fun chooseCardsToDelve(
            genericAmount: Int,
            grave: CardCollection,
        ): CardCollectionView = own.chooseCardsToDelve(genericAmount, grave)

        override fun choosePermanentsToSacrifice(
            sa: SpellAbility?,
            min: Int,
            max: Int,
            validTargets: CardCollectionView,
            message: String?,
        ): CardCollectionView = own.choosePermanentsToSacrifice(sa, min, max, validTargets, message)

        override fun chooseNumberForCostReduction(
            sa: SpellAbility,
            min: Int,
            max: Int,
        ): Int = own.chooseNumberForCostReduction(sa, min, max)

        override fun chooseSingleStaticAbility(possibleStatics: List<StaticAbility>): StaticAbility =
            own.chooseSingleStaticAbility(possibleStatics)

        override fun choosePlayerToAssistPayment(
            optionList: FCollectionView<Player>,
            sa: SpellAbility,
            title: String?,
            max: Int,
        ): Player? = own.choosePlayerToAssistPayment(optionList, sa, title, max)

        override fun helpPayForAssistSpell(
            cost: ManaCostBeingPaid,
            sa: SpellAbility,
            max: Int,
            requested: Int,
        ): Boolean = own.helpPayForAssistSpell(cost, sa, max, requested)

        override fun confirmStaticApplication(
            hostCard: Card,
            mode: PlayerActionConfirmMode?,
            message: String?,
            logic: String?,
        ): Boolean = own.confirmStaticApplication(hostCard, mode, message, logic)
    }
}

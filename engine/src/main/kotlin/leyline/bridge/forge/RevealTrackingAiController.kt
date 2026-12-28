package leyline.bridge.forge

import forge.ai.PlayerControllerAi
import forge.game.Game
import forge.game.GameEntity
import forge.game.GameObject
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardCollectionView
import forge.game.card.CardView
import forge.game.player.DelayedReveal
import forge.game.player.Player
import forge.game.player.PlayerView
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import forge.util.collect.FCollectionView
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.handoff.recordChosenPile
import leyline.bridge.interaction.RevealKnowledge
import leyline.bridge.interaction.SpellAbilityShapes
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.RevealZone
import leyline.bridge.types.SeatId
import leyline.bridge.types.Seating

/**
 * Native AI controller that also publishes reveals visible to its tracked viewer, and as
 * `ChoiceResult` rows the piles it chooses and the choices Forge announces to it.
 */
class RevealTrackingAiController(
    private val trackedGame: Game,
    player: Player,
    private val promptBridge: InteractivePromptBridge,
    private val viewerSeatId: SeatId,
    private val seating: Seating,
    private val onCardCopyCreated: (Card) -> Unit = {},
    /** The seat that starts, when the match's die roll decides it; null leaves the choice to Forge's AI. */
    private val startingPlayer: (() -> Player)? = null,
    private val privateLook: () -> Boolean = {
        SpellAbilityShapes.isPrivateLook(trackedGame.stack.firstOrNull()?.spellAbility, player)
    },
    private val currentSourceCardId: () -> ForgeCardId? = {
        trackedGame.stack
            .firstOrNull()
            ?.spellAbility
            ?.hostCard
            ?.id
            ?.takeIf { it > 0 }
            ?.let(::ForgeCardId)
    },
) : PlayerControllerAi(trackedGame, player, player.lobbyPlayer) {
    override fun chooseStartingPlayer(isFirstGame: Boolean): Player = startingPlayer?.invoke() ?: super.chooseStartingPlayer(isFirstGame)

    override fun playSaFromPlayEffect(tgtSA: SpellAbility): Boolean {
        // protocol: Paradigm.copy-created
        if (SpellAbilityShapes.isParadigmCopyCast(tgtSA)) tgtSA.hostCard?.let(onCardCopyCreated)
        return super.playSaFromPlayEffect(tgtSA)
    }

    override fun reveal(
        cards: CardCollectionView,
        zone: ZoneType,
        owner: Player,
        messagePrefix: String?,
        addSuffix: Boolean,
    ) {
        super.reveal(cards, zone, owner, messagePrefix, addSuffix)
        // One effect can show cards of several players while [owner] names only the first card's.
        cards.groupBy { RevealKnowledge.knower(it, zone, resolvingLook()) }.forEach { (knower, known) ->
            record(known.map { ForgeCardId(it.id) }, zone, seating.seatOf(knower))
        }
    }

    override fun reveal(
        cards: List<CardView>,
        zone: ZoneType,
        owner: PlayerView,
        messagePrefix: String?,
        addSuffix: Boolean,
    ) {
        super.reveal(cards, zone, owner, messagePrefix, addSuffix)
        cards.groupBy { RevealKnowledge.knowerId(it, zone, resolvingLook()) ?: owner.id }.forEach { (knowerId, known) ->
            val knowerSeat =
                seating.playerSeats[knowerId] ?: trackedGame.players.firstOrNull { it.id == knowerId }?.let(seating::seatOf)
            // Library cards in this form are always one player's look. A hand can be a public reveal.
            if (knowerSeat != null) record(known.map { ForgeCardId(it.id) }, zone, knowerSeat, zone == ZoneType.Library || privateLook())
        }
    }

    override fun chooseCardsPile(
        sa: SpellAbility,
        pile1: CardCollectionView,
        pile2: CardCollectionView,
        faceUp: String,
    ): Boolean =
        super.chooseCardsPile(sa, pile1, pile2, faceUp).also {
            promptBridge.recordChosenPile(sa, pile1, pile2, it, seating.seatOf(player))
        }

    override fun chooseNumber(
        sa: SpellAbility,
        title: String,
        min: Int,
        max: Int,
    ): Int = super.chooseNumber(sa, title, min, max).also { promptBridge.recordChosenNumber(player, sa, it, seating) }

    override fun chooseNumber(
        sa: SpellAbility,
        title: String,
        options: List<Int>,
        relatedPlayer: Player?,
    ): Int = super.chooseNumber(sa, title, options, relatedPlayer).also { promptBridge.recordChosenNumber(player, sa, it, seating) }

    override fun <T : GameEntity> chooseSingleEntityForEffect(
        optionList: FCollectionView<T>,
        delayedReveal: DelayedReveal?,
        sa: SpellAbility?,
        title: String?,
        isOptional: Boolean,
        targetedPlayer: Player?,
        params: MutableMap<String, Any>?,
    ): T? =
        if (sa?.api == ApiType.CompanionChoose) {
            chooseDesignatedCompanion(optionList, player)
        } else {
            super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, targetedPlayer, params)
        }

    override fun notifyOfValue(
        saSource: SpellAbility?,
        realtedTarget: GameObject?,
        value: String?,
    ) {
        super.notifyOfValue(saSource, realtedTarget, value)
        promptBridge.recordAnnouncedChoice(player, saSource, realtedTarget, value, seating)
    }

    private fun resolvingLook(): Boolean = RevealKnowledge.isLook(trackedGame.stack.firstOrNull()?.spellAbility)

    private fun record(
        cardIds: List<ForgeCardId>,
        zone: ZoneType,
        ownerSeatId: SeatId,
        lookOnly: Boolean = privateLook(),
    ) {
        promptBridge.recordReveal(cardIds, ownerSeatId, viewerSeatId, revealZone(zone), currentSourceCardId(), lookOnly)
    }

    @Suppress("ElseCaseInsteadOfExhaustiveWhen")
    private fun revealZone(zone: ZoneType): RevealZone? =
        when (zone) {
            ZoneType.Hand -> RevealZone.HAND
            ZoneType.Library -> RevealZone.LIBRARY
            ZoneType.Sideboard -> RevealZone.SIDEBOARD
            ZoneType.Graveyard -> RevealZone.GRAVEYARD
            ZoneType.Battlefield -> RevealZone.BATTLEFIELD
            ZoneType.Exile -> RevealZone.EXILE
            ZoneType.Command -> RevealZone.COMMAND
            ZoneType.Stack -> RevealZone.STACK
            else -> null
        }
}

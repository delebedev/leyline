package leyline.bridge

import forge.card.CardStateName
import forge.game.Game
import forge.game.card.Card
import forge.game.player.Player
import forge.game.spellability.LandAbility
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import leyline.bridge.types.ForgeCardId

/**
 * One Forge-owned traversal of candidates available during a priority window.
 * Tests construct it directly to fix an order Forge leaves unspecified.
 */
class PriorityActionCandidates internal constructor(
    private val byCardId: Map<Int, CardCandidates>,
    private val prohibitedByCardId: Map<Int, List<ProhibitedCast>> = emptyMap(),
) {
    data class CardCandidates(
        val card: Card,
        val casts: List<SpellAbility>,
        val activations: List<SpellAbility>,
        val manaAbilities: List<SpellAbility>,
        val landAbility: LandAbility?,
        val mdfcLandAbility: LandAbility?,
    )

    /** Every card's candidates, in traversal order. */
    internal val all: Collection<CardCandidates> get() = byCardId.values

    operator fun contains(card: Card): Boolean = card.id in byCardId

    internal fun prohibitedCasts(card: Card): List<ProhibitedCast> = prohibitedByCardId[card.id].orEmpty()

    fun forCard(card: Card): CardCandidates =
        byCardId[card.id]
            ?: CardCandidates(card, emptyList(), emptyList(), emptyList(), null, null)

    internal fun forCard(cardId: ForgeCardId): CardCandidates? = byCardId[cardId.value]

    fun hasLegalNonManaAction(
        player: Player,
        isOwnTurn: Boolean = player.game.phaseHandler.isPlayerTurn(player),
    ): Boolean =
        ActionAvailability.stableTapChecks(player.game) {
            byCardId.values.any { candidate ->
                candidate.casts.any { ActionAvailability.canExecute(it, player) } ||
                    candidate.activations.any { ActionAvailability.canExecute(it, player) } ||
                    (isOwnTurn && candidate.landAbility?.let { player.canPlayLand(candidate.card, false, it) } == true) ||
                    (isOwnTurn && candidate.mdfcLandAbility?.canPlay() == true)
            }
        }

    /**
     * Whether the player could play nothing but spells they may cast at other times too.
     * A spell limited to certain steps, such as "Cast this spell only during combat", is not one of those,
     * and neither are foretelling and suspending a card.
     */
    fun hasOnlyUnrestrictedSpells(player: Player): Boolean =
        ActionAvailability.stableTapChecks(player.game) {
            byCardId.values.none { candidate ->
                (candidate.activations + candidate.casts.filter { !it.isSpell || it.restrictions.phases.isNotEmpty() })
                    .any { ActionAvailability.canExecute(it, player) }
            }
        }

    companion object {
        fun query(
            game: Game,
            player: Player,
        ): PriorityActionCandidates {
            val handIds = player.getZone(ZoneType.Hand).cards.mapTo(mutableSetOf()) { it.id }
            val prohibited = mutableMapOf<Int, List<ProhibitedCast>>()
            val candidates =
                ActionAvailability.stableTapChecks(game) {
                    candidateCards(game, player).associate { card ->
                        card.id to buildCandidate(card, player, handIds, prohibited = prohibited)
                    }
                }
            return PriorityActionCandidates(candidates, prohibited)
        }

        fun hasLegalNonManaAction(
            game: Game,
            player: Player,
            isOwnTurn: Boolean = game.phaseHandler.isPlayerTurn(player),
        ): Boolean {
            val handIds = player.getZone(ZoneType.Hand).cards.mapTo(mutableSetOf()) { it.id }
            return ActionAvailability.stableTapChecks(game) {
                candidateCards(game, player).any { card ->
                    val candidate = buildCandidate(card, player, handIds, includeMana = false)
                    candidate.casts.any { ActionAvailability.canExecute(it, player) } ||
                        candidate.activations.any { ActionAvailability.canExecute(it, player) } ||
                        (isOwnTurn && candidate.landAbility?.let { player.canPlayLand(card, false, it) } == true) ||
                        (isOwnTurn && candidate.mdfcLandAbility?.canPlay() == true)
                }
            }
        }

        private fun candidateCards(
            game: Game,
            player: Player,
        ): List<Card> =
            (
                // The player's own hand in full; another player's hand only for cards Forge grants
                // this player a play permission on (Sen Triplets), not ones it may merely look at.
                player.getZone(ZoneType.Hand).cards +
                    game.players
                        .filter { it != player }
                        .flatMap { it.getZone(ZoneType.Hand).cards }
                        .filter { card -> card.mayPlay(player).any { it.grantsZonePermissions() } } +
                    player.getZone(ZoneType.Battlefield).cards +
                    otherActivationSources(game, player) +
                    game.getCardsIn(
                        listOf(
                            ZoneType.Graveyard,
                            ZoneType.Exile,
                            ZoneType.Command,
                        ),
                    ) +
                    game.players.flatMap { it.getZone(ZoneType.Library).getCardsPlayerCanActivate(player) }
            ).distinctBy { it.id }

        private fun otherActivationSources(
            game: Game,
            player: Player,
        ): List<Card> =
            game.players
                .asSequence()
                .filter { it != player }
                .flatMap { it.getZone(ZoneType.Battlefield).cards.asSequence() }
                .filter { card -> !card.isPhasedOut && card.spellAbilities.any(SpellAbility::hasNonControllerActivator) }
                .toList()

        private fun buildCandidate(
            card: Card,
            player: Player,
            handIds: Set<Int>,
            includeMana: Boolean = true,
            prohibited: MutableMap<Int, List<ProhibitedCast>>? = null,
        ): CardCandidates {
            if (card.isInPlay && card.controller != player) {
                return CardCandidates(
                    card = card,
                    casts = emptyList(),
                    activations = getNonManaActivatedAbilities(card, player),
                    manaAbilities =
                        if (includeMana) {
                            getPlayableManaAbilities(card, player).filter { ActionAvailability.canExecute(it, player) }
                        } else {
                            emptyList()
                        },
                    landAbility = null,
                    mdfcLandAbility = null,
                )
            }
            val backIsLand = card.isModal && card.hasState(CardStateName.Backside) && card.getState(CardStateName.Backside).type.isLand
            // Forge's alternate-host pass finds permissions on the back land
            // even when the front is a spell.
            val modalLands =
                if (backIsLand) card.getAllPossibleAbilities(player, true).filterIsInstance<LandAbility>() else emptyList()
            val landAbility =
                when {
                    backIsLand -> modalLands.firstOrNull { it.cardStateName != CardStateName.Backside }
                    isPlayableAsLand(card) -> getPlayableLandAbility(card, player)
                    else -> null
                }
            val mdfcLandAbility =
                modalLands.firstOrNull { it.cardStateName == CardStateName.Backside }
                    // Only the hand also presents an inactive back-land action.
                    ?: if (backIsLand && card.id in handIds) buildMdfcBackLandAbility(card)?.also { it.activatingPlayer = player } else null
            val casts = collectCastableAbilities(card, player, collectProhibitions = prohibited != null && card.id in handIds)
            if (casts.prohibited.isNotEmpty()) prohibited?.set(card.id, casts.prohibited)
            return CardCandidates(
                card = card,
                casts = casts.allowed,
                activations = getNonManaActivatedAbilities(card, player),
                // Forge's canPlay owns the activation zone, so a mana ability that works from
                // a graveyard, exile, the command zone or a hand is listed wherever Forge allows it.
                manaAbilities = if (includeMana) getPlayableManaAbilities(card, player) else emptyList(),
                landAbility = landAbility,
                mdfcLandAbility = mdfcLandAbility,
            )
        }
    }
}

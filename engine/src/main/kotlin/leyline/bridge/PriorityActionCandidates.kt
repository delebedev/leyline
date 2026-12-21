package leyline.bridge

import forge.game.Game
import forge.game.card.Card
import forge.game.player.Player
import forge.game.spellability.LandAbility
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import leyline.FaultContainment

/**
 * One Forge-owned traversal of candidates available during a priority window.
 * Tests construct it directly to fix an order Forge leaves unspecified.
 *
 * A card whose listing throws is left out of the window, so the player is offered every other
 * card's actions and the game goes on ([FaultContainment]).
 */
class PriorityActionCandidates internal constructor(
    private val byCardId: Map<Int, CardCandidates>,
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

    fun forCard(card: Card): CardCandidates =
        byCardId[card.id]
            ?: CardCandidates(card, emptyList(), emptyList(), emptyList(), null, null)

    fun hasLegalNonManaAction(
        player: Player,
        isOwnTurn: Boolean = player.game.phaseHandler.playerTurn == player,
    ): Boolean =
        ActionAvailability.stableTapChecks(player.game) {
            byCardId.values.any { candidate ->
                listing(candidate.card, { false }) { candidate.hasLegalNonManaAction(player, isOwnTurn) }
            }
        }

    companion object {
        fun query(
            game: Game,
            player: Player,
        ): PriorityActionCandidates {
            val handIds = player.getZone(ZoneType.Hand).cards.mapTo(mutableSetOf()) { it.id }
            return PriorityActionCandidates(
                ActionAvailability.stableTapChecks(game) {
                    buildMap {
                        for (card in candidateCards(game, player)) {
                            listing(card, { null }) { buildCandidate(card, player, handIds) }?.let { put(card.id, it) }
                        }
                    }
                },
            )
        }

        fun hasLegalNonManaAction(
            game: Game,
            player: Player,
            isOwnTurn: Boolean = game.phaseHandler.playerTurn == player,
        ): Boolean {
            val handIds = player.getZone(ZoneType.Hand).cards.mapTo(mutableSetOf()) { it.id }
            return ActionAvailability.stableTapChecks(game) {
                candidateCards(game, player).any { card ->
                    listing(card, { false }) {
                        buildCandidate(card, player, handIds, includeMana = false).hasLegalNonManaAction(player, isOwnTurn)
                    }
                }
            }
        }

        private fun CardCandidates.hasLegalNonManaAction(
            player: Player,
            isOwnTurn: Boolean,
        ): Boolean =
            casts.any { ActionAvailability.canExecute(it, player) } ||
                activations.any { ActionAvailability.canExecute(it, player) } ||
                (isOwnTurn && landAbility?.let { player.canPlayLand(card, false, it) } == true) ||
                (isOwnTurn && mdfcLandAbility?.canPlay() == true)

        private inline fun <T> listing(
            card: Card,
            fallback: () -> T,
            block: () -> T,
        ): T = FaultContainment.contain({ "the priority actions of $card" }, fallback, block)

        private fun candidateCards(
            game: Game,
            player: Player,
        ): List<Card> =
            (
                player.getZone(ZoneType.Hand).cards +
                    player.getZone(ZoneType.Battlefield).cards +
                    game.getCardsIn(
                        listOf(
                            ZoneType.Graveyard,
                            ZoneType.Exile,
                            ZoneType.Command,
                        ),
                    ) +
                    game.players.flatMap { it.getZone(ZoneType.Library).getCardsPlayerCanActivate(player) }
            ).distinctBy { it.id }

        private fun buildCandidate(
            card: Card,
            player: Player,
            handIds: Set<Int>,
            includeMana: Boolean = true,
        ): CardCandidates {
            val landAbility =
                if (isPlayableAsLand(card)) {
                    getPlayableLandAbility(card, player)
                } else {
                    null
                }
            val mdfcLandAbility =
                if (card.id in handIds) {
                    buildMdfcBackLandAbility(card)?.also { it.activatingPlayer = player }
                } else {
                    null
                }
            return CardCandidates(
                card = card,
                casts = getAllCastableAbilities(card, player),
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

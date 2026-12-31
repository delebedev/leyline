package leyline.game.bundle

import forge.game.card.Card
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbilityAdditionalActivations
import leyline.bridge.getNonManaActivatedAbilities
import leyline.bridge.perTurnActivationLimit
import leyline.bridge.types.AbilityIdentitySource
import leyline.bridge.types.AbilityLookup
import leyline.bridge.types.AbilityLookupMiss
import leyline.game.data.CardData
import leyline.game.snapshot.GsmSnapshot
import leyline.game.state.AbilityExhaustionFacts
import leyline.game.state.AbilityIdentityLedger
import leyline.game.state.AbilityRegistry
import leyline.game.state.GameBridge

/** Live shell adapter for final ability-exhaustion display rows at one frame cut. */
object AbilityExhaustionFactsCapture {
    fun capture(
        snapshot: GsmSnapshot,
        bridge: GameBridge,
    ): AbilityExhaustionFacts {
        val rows = mutableListOf<AbilityExhaustionFacts.Row>()
        for (bound in snapshot.boundCards.values) {
            val card = bridge.findCard(bound.forgeCardId) ?: continue
            val player = card.controller ?: continue
            val exhausted = spentAbilities(card, player, bound.snapshot.isOnBattlefield)
            if (exhausted.isEmpty()) continue
            for ((ability, remaining) in exhausted) {
                val identity =
                    AbilityRegistry.resolveActivated(
                        card,
                        ability,
                        { source -> if (source == card) bound.data else bridge.cardRepository.findByGrpId(bridge.resolveGrpId(source)) },
                        bridge::abilityRegistryFor,
                    )
                val row = identity.abilityGrpId.takeIf { it != 0 }
                bridge.abilityIdentities.ledger.record(
                    AbilityIdentityLedger.Site.Exhaustion,
                    row?.let { AbilityLookup.Resolved(it, AbilityIdentitySource.Registry) }
                        ?: AbilityLookup.Missing(AbilityLookupMiss.NoRow),
                )
                val abilityGrpId = row ?: continue
                rows +=
                    AbilityExhaustionFacts.Row(
                        sourceForgeCardId = bound.forgeCardId,
                        abilityGrpId = abilityGrpId,
                        usesRemaining = remaining,
                        uniqueAbilityId =
                            when {
                                ability.isBoast -> BOAST_UNIQUE_ABILITY_ID
                                identity.uniqueAbilityId != null -> identity.uniqueAbilityId
                                ability.isExhaust || ability.isPowerUp -> uniqueAbilityIdFor(bound.data, abilityGrpId)
                                else -> continue
                            },
                    )
            }
        }
        return AbilityExhaustionFacts(rows)
    }

    private fun spentAbilities(
        card: Card,
        player: Player,
        onBattlefield: Boolean,
    ): List<Pair<SpellAbility, Int>> {
        val baseAbilities = card.allSpellAbilities.orEmpty()
        // The listing binds the card's controller for its probe. Forge may be
        // waiting to resume a live activation by another player on this card.
        val otherActivators =
            baseAbilities.mapNotNull { ability ->
                ability.activatingPlayer?.takeIf { it !== player }?.let { ability to it }
            }
        try {
            return (baseAbilities + card.manaAbilities.orEmpty() + getNonManaActivatedAbilities(card, player, baseAbilities))
                .distinctBy { it.id }
                .mapNotNull { ability ->
                    val used =
                        when {
                            ability.isExhaust || ability.isPowerUp -> ability.activationsThisGame
                            ability.isBoast || (onBattlefield && ability.isActivatedAbility) -> ability.activationsThisTurn
                            else -> 0
                        }
                    if (used == 0) return@mapNotNull null
                    val limit =
                        when {
                            ability.isBoast || ability.isExhaust || ability.isPowerUp ->
                                StaticAbilityAdditionalActivations.getLimit(card, ability, player)
                            else -> ability.perTurnActivationLimit()
                        }
                    limit?.let { ability to (it - used).coerceAtLeast(0) }
                }
        } finally {
            otherActivators.forEach { (ability, activator) -> ability.activatingPlayer = activator }
        }
    }

    private fun uniqueAbilityIdFor(
        cardData: CardData?,
        abilityGrpId: Int,
    ): Int =
        cardData
            ?.abilityIds
            .orEmpty()
            .indexOfFirst { (grpId, _) -> grpId == abilityGrpId }
            .takeIf { it >= 0 }
            ?.let { INITIAL_UNIQUE_ABILITY_ID + it }
            ?: INITIAL_UNIQUE_ABILITY_ID

    private const val INITIAL_UNIQUE_ABILITY_ID = 50
    private const val BOAST_UNIQUE_ABILITY_ID = 374
}

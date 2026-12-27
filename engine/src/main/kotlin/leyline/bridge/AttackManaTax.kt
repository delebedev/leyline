package leyline.bridge

import forge.card.mana.ManaCost
import forge.game.GameEntity
import forge.game.card.Card
import forge.game.combat.CombatUtil
import forge.game.cost.Cost
import forge.game.cost.CostPartMana
import forge.game.player.Player
import forge.game.staticability.StaticAbility
import forge.game.zone.ZoneType
import leyline.game.state.GameBridge

/** Translate the plain-mana slice of Forge's attack costs; other costs still use Forge's individual payment. */
internal object AttackManaTax {
    fun total(costs: Collection<Cost>): Cost? {
        if (costs.isEmpty() ||
            costs.any { it.costParts.singleOrNull()?.javaClass != CostPartMana::class.java || !it.totalMana.isPureGeneric }
        ) {
            return null
        }
        return costs
            .fold(Cost(ManaCost.ZERO, true)) { sum, cost -> sum.add(cost) }
            .takeUnless { it.totalMana.isZero }
    }

    fun quote(
        attacker: Player,
        declaration: Map<Card, GameEntity>,
        optional: List<Card>,
    ): Map<StaticAbility, Cost> {
        val game = attacker.game
        val costs = declaration.mapNotNull { (card, defender) -> CombatUtil.getAttackCost(game, card, defender, optional) }
        if (total(costs) == null) return emptyMap()
        return buildMap {
            for (source in game.getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES)) {
                for (ability in source.staticAbilities) {
                    val parts = declaration.mapNotNull { (card, defender) -> ability.getAttackCost(card, defender, optional) }
                    total(parts)?.let { put(ability, it) }
                }
            }
        }
    }

    fun groupId(
        ability: StaticAbility,
        bridge: GameBridge,
    ): Int {
        val card = ability.hostCard
        val data = bridge.cardRepository.findByGrpId(bridge.resolveGrpId(card)) ?: return 0
        return bridge.abilityRegistryFor(card, data)?.forStaticAbility(ability.definitionId) ?: 0
    }
}

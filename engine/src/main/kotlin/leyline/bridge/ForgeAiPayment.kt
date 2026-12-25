package leyline.bridge

import forge.ai.ComputerUtilCost
import forge.ai.SpellApiToAi
import forge.game.cost.Cost
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.util.collect.FCollectionView

/**
 * Whether Forge AI would have [payer] pay [cost] while [ability] resolves: the two checks its own seats make
 * before they pay, without the payment. Ask it with the AI as [payer]'s controller.
 */
internal fun aiPaysUnlessCost(
    payer: Player,
    ability: SpellAbility,
    cost: Cost,
    alreadyPaid: Boolean,
    payers: FCollectionView<Player>,
): Boolean =
    SpellApiToAi.Converter.get(ability).willPayUnlessCost(payer, ability, cost, alreadyPaid, payers) &&
        ComputerUtilCost.canPayCost(cost, ability, payer, true)

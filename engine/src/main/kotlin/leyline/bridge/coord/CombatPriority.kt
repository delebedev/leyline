package leyline.bridge.coord

import forge.game.card.Card
import forge.game.cost.CostSacrifice
import forge.game.phase.PhaseType
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import leyline.bridge.ActionAvailability
import leyline.bridge.PriorityActionCandidates

/** A mana ability can be the point of blocking even when the mana has no use. */
internal fun canSacrificeBlocker(
    player: Player,
    candidates: PriorityActionCandidates,
): Boolean {
    val game = player.game
    if (game.phaseHandler.phase != PhaseType.COMBAT_DECLARE_BLOCKERS) return false
    val blockers = game.combat?.allBlockers ?: return false
    return blockers.any { blocker ->
        blocker.controller == player &&
            candidates.all.any { candidate ->
                candidate.manaAbilities.any { it.canSacrifice(blocker) && ActionAvailability.canExecute(it, player) }
            }
    }
}

/** For an available ability, ask Forge whether this permanent fits its sacrifice cost. */
internal fun SpellAbility.canSacrifice(card: Card): Boolean =
    payCosts?.costParts.orEmpty().any { cost ->
        cost is CostSacrifice &&
            card.controller == activatingPlayer &&
            card.canBeSacrificedBy(this, false) &&
            if (cost.payCostFromSource()) {
                card == hostCard
            } else {
                card.isValid(cost.type.split(';').toTypedArray(), activatingPlayer, hostCard, this)
            }
    }

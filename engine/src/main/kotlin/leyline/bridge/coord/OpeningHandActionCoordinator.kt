package leyline.bridge.coord

import forge.game.ability.ApiType
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import leyline.bridge.handoff.BlockingInteraction
import leyline.bridge.handoff.BlockingInteractionRuntime
import leyline.bridge.types.ForgeCardId

/**
 * Chooses the abilities a player uses from their opening hand before the first turn (CR 103.6).
 *
 * Every usable ability is offered in one opening-hand actions request. The player takes one or more of them
 * and is asked again about the rest until they pass or none remain. An answer nobody chose takes the
 * battlefield puts and declines the rest. Forge uses the taken abilities in the order they were taken.
 */
class OpeningHandActionCoordinator(
    private val interactionRuntime: BlockingInteractionRuntime,
    private val timeoutMs: () -> Long?,
) {
    fun choose(usable: List<SpellAbility>): List<SpellAbility> {
        val remaining = usable.filter { it.hostCard != null }.toMutableList()
        val taken = mutableListOf<SpellAbility>()
        while (remaining.isNotEmpty()) {
            val offers =
                remaining.map {
                    BlockingInteraction.OpeningHandActions.Offer(
                        ForgeCardId(it.hostCard.id),
                        it.isOpeningHandBattlefieldPut(),
                    )
                }
            val answer = interactionRuntime.awaitOpeningHandActions(BlockingInteraction.OpeningHandActions(offers), timeoutMs())
            val chosen = answer.taken.distinct().map(remaining::get)
            taken += chosen
            remaining -= chosen.toSet()
            if (answer.final || chosen.isEmpty()) break
        }
        return taken
    }
}

private fun SpellAbility.isOpeningHandBattlefieldPut(): Boolean =
    api == ApiType.ChangeZone &&
        hostCard?.zone?.zoneType == ZoneType.Hand &&
        getParam("Origin") == "Hand" &&
        getParam("Destination") == "Battlefield"

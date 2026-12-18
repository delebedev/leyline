package leyline.bridge.coord

import forge.game.ability.ApiType
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import leyline.bridge.handoff.OptionalActionGate

/**
 * Chooses the abilities a player uses from their opening hand before the first turn (CR 103.6).
 *
 * Beginning the game with the card on the battlefield is used without asking. Every other opening-hand ability,
 * such as revealing the card so an effect happens at the first upkeep, is asked with the optional action request;
 * a request that times out declines, as does every automated answer. Forge uses the chosen abilities in the order returned.
 */
class OpeningHandActionCoordinator(
    private val optionalActionGate: OptionalActionGate,
) {
    fun choose(usable: List<SpellAbility>): List<SpellAbility> = usable.filter { it.isOpeningHandBattlefieldPut() || ask(it) }

    private fun ask(ability: SpellAbility): Boolean = ability.hostCard?.let(optionalActionGate::awaitOpeningHandAction) ?: false
}

private fun SpellAbility.isOpeningHandBattlefieldPut(): Boolean =
    api == ApiType.ChangeZone &&
        hostCard?.zone?.zoneType == ZoneType.Hand &&
        getParam("Origin") == "Hand" &&
        getParam("Destination") == "Battlefield"

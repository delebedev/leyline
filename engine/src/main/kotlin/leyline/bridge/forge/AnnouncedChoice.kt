package leyline.bridge.forge

import forge.game.GameObject
import forge.game.ability.ApiType
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.handoff.PromptSideEffect
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.Seating
import leyline.bridge.types.StaticChoiceIds
import wotc.mtgo.gre.external.messaging.Messages.StaticList

/**
 * Publishes a choice Forge announces to the other players (`notifyOfValue`) as static-list
 * `ChoiceResult` rows, one per value: a chosen type, chosen colors, or a chosen protection
 * color. The rows name [sa]'s card and the chooser's seat.
 *
 * Leyline's own prompts record the choices they ask, so an announcement is recorded only for
 * a choice no prompt asked: one a computer player made, or one made at random. Forge
 * announces a choice to every player but the chooser, and a random one to every player, so
 * exactly one [receiver] records it: the chooser itself when it is a prompted seat, since it
 * hears only of its random choices, otherwise the first other player.
 */
fun InteractivePromptBridge.recordAnnouncedChoice(
    receiver: Player,
    sa: SpellAbility?,
    chosenBy: GameObject?,
    value: String?,
    seating: Seating,
) {
    val chooser = chosenBy as? Player ?: return
    val recorder = if (chooser.controller is PlayerController) chooser else receiver.game.players.firstOrNull { it != chooser }
    if (receiver != recorder || sa == null || value == null) return
    val source = sa.hostCard?.id?.takeIf { it > 0 } ?: return
    val (domain, values) = announcedValues(sa, value) ?: return
    values.forEach {
        journal.record(PromptSideEffect.ChoiceResult(ForgeCardId(source), seating.seatOf(chooser), it, domain.number, sentiment = 2))
    }
}

/** Parameters that narrow a color choice below all five colors. */
private val NARROWED_COLOR_CHOICE = listOf("Choices", "ColorsFrom", "Exclude", "ExcludeColorsFrom")

/** The list and values a prompt for the same choice would offer; null when the value has no list value. */
private fun announcedValues(
    sa: SpellAbility,
    value: String,
): Pair<StaticList, List<Int>>? =
    when (sa.api) {
        ApiType.ChooseType ->
            if (sa.getParam("Type") == "Card") {
                StaticChoiceIds.cardTypeIdFor(value)?.let { StaticList.CardTypes to listOf(it) }
            } else {
                StaticChoiceIds.subtypeIdFor(value)?.let { StaticList.SubTypes to listOf(it) }
            }
        ApiType.ChooseColor ->
            colorIds(value)?.let { (if (NARROWED_COLOR_CHOICE.any(sa::hasParam)) StaticList.CardColors else StaticList.Colors) to it }
        ApiType.Protection, ApiType.ProtectionAll -> colorIds(value)?.let { StaticList.CardColors to it }
        else -> null
    }

/** Color ids of an announced list such as "white and blue"; null when any part is not a color. */
private fun colorIds(value: String): List<Int>? =
    value
        .split(Regex("[^A-Za-z]+"))
        .filter { it.isNotEmpty() && !it.equals("and", ignoreCase = true) }
        .map { if (it.equals("colorless", ignoreCase = true)) 0 else StaticChoiceIds.colorIdForName(it) ?: return null }
        .ifEmpty { null }

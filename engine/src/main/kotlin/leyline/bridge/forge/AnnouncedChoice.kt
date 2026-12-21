package leyline.bridge.forge

import forge.card.ColorSet
import forge.game.GameObject
import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.card.CardUtil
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
 * color. The rows name [sa]'s card and the chooser's seat. A number chosen at random is one row
 * with no domain, `Choice_Options` 1 and sentiment 5.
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
    if (sa.api == ApiType.ChooseNumber && sa.hasParam("Random")) {
        val number = value.toIntOrNull() ?: return
        journal.record(PromptSideEffect.ChoiceResult(ForgeCardId(source), seating.seatOf(chooser), number, sentiment = 5, options = 1))
        return
    }
    val (domain, values) = announcedValues(sa, value) ?: return
    values.forEach {
        journal.record(PromptSideEffect.ChoiceResult(ForgeCardId(source), seating.seatOf(chooser), it, domain.number, sentiment = 2))
    }
}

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
            colorIds(value)?.let { StaticChoiceIds.colorListFor(offeredColors(sa)) to it }
        ApiType.Protection, ApiType.ProtectionAll -> colorIds(value)?.let { StaticList.CardColors to it }
        else -> null
    }

/**
 * Publishes a number [chooser] chose for a `ChooseNumber` effect as a `number` `ChoiceResult` row.
 * Forge does not announce most chosen numbers, so the chooser's own controller records its answer:
 * exactly one row per choice, for every seat. A number chosen at random is announced instead.
 */
fun InteractivePromptBridge.recordChosenNumber(
    chooser: Player,
    sa: SpellAbility,
    value: Int,
    seating: Seating,
) {
    // A secretly chosen number, and an opponent's guess at it, stay hidden. `ChooseAnyNumber` is an
    // open amount (mana to pay; Volcano Hellion's damage), and a number a later `UnlessCost` pays
    // (energy, life or mana to pay) is an amount to pay: neither gets a row.
    if (sa.api != ApiType.ChooseNumber || sa.hasParam("Secretly") || sa.hasParam("ChooseAnyNumber") || sa.paysChosenNumber()) return
    val source = sa.hostCard?.id?.takeIf { it > 0 } ?: return
    journal.record(PromptSideEffect.ChoiceResult(ForgeCardId(source), seating.seatOf(chooser), value, numberDomain = true))
}

/** True when an `UnlessCost` in this ability's sub-ability chain pays the number chosen here (`Count$ChosenNumber`). */
private fun SpellAbility.paysChosenNumber(): Boolean =
    generateSequence(this) { it.subAbility }.any { sub ->
        sub.getParam("UnlessCost")?.let { cost ->
            Regex("[A-Za-z]\\w*").findAll(cost).any { sub.getSVar(it.value) == "Count\$ChosenNumber" }
        } ?: false
    }

/** The colors `ChooseColorEffect` offers for [sa]: its `Choices` or `ColorsFrom` colors, less any excluded ones. */
private fun offeredColors(sa: SpellAbility): ColorSet {
    fun definedColors(param: String): Int =
        sa.getParam(param)?.let { CardUtil.getColorsFromCards(AbilityUtils.getDefinedCards(sa.hostCard, it, sa)).color.toInt() } ?: 0
    val offered =
        when {
            sa.hasParam("ColorsFrom") -> definedColors("ColorsFrom")
            sa.hasParam("Choices") -> ColorSet.fromNames(sa.getParam("Choices").split(",")).color.toInt()
            else -> ColorSet.WUBRG.color.toInt()
        }
    val excluded =
        (sa.getParam("Exclude")?.let { ColorSet.fromNames(it.split(",")).color.toInt() } ?: 0) or definedColors("ExcludeColorsFrom")
    return ColorSet.fromMask(offered and excluded.inv())
}

/** Color ids of an announced list such as "white and blue"; null when any part is not a color. */
private fun colorIds(value: String): List<Int>? =
    value
        .split(Regex("[^A-Za-z]+"))
        .filter { it.isNotEmpty() && !it.equals("and", ignoreCase = true) }
        .map { if (it.equals("colorless", ignoreCase = true)) 0 else StaticChoiceIds.colorIdForName(it) ?: return null }
        .ifEmpty { null }

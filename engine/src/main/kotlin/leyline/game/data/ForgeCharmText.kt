package leyline.game.data

import forge.game.cost.Cost
import forge.util.Lang

/**
 * Rules text of a Forge `Charm` (modal) ability. Its script line names the modes
 * in `Choices` and carries no description, so the text is composed the way Forge
 * describes a charm: the choose clause, then one line per mode. A mode count
 * Forge computes in game reads as its minimum.
 *
 * [modes] resolves a `Choices` variable to its parameters; returns null when
 * [params] is not a charm or names a mode [modes] cannot resolve.
 */
internal fun charmAbilityText(
    params: Map<String, String>,
    keywords: Collection<String>,
    modes: (String) -> Map<String, String>?,
): String? {
    if (listOf("AB", "SP", "DB").none { params[it] == "Charm" }) return null
    val choices = params["Choices"]?.split(',')?.map { modes(it.trim()) ?: return null } ?: return null
    val spree = "Spree" in keywords
    val tiered = "Tiered" in keywords
    val lines =
        choices.map { mode ->
            val description = mode["SpellDescription"].orEmpty()
            when {
                spree -> "+ ${modeCost(mode)} — $description"
                tiered -> "• ${mode["PrecostDesc"].orEmpty()} — ${modeCost(mode)} — $description"
                mode["Pawprint"] != null -> "${"{P}".repeat(mode.getValue("Pawprint").toIntOrNull() ?: 1)} — $description"
                else -> "• $description"
            }
        }
    if (spree || tiered) return lines.joinToString("\n")
    return (listOf(chooseClause(params, choices.size)) + lines).joinToString("\n")
}

private fun modeCost(mode: Map<String, String>): String =
    mode["ModeCost"]?.let { runCatching { Cost(it, false).toSimpleString() }.getOrNull() } ?: "0"

private fun chooseClause(
    params: Map<String, String>,
    choiceCount: Int,
): String {
    val repeat = "CanRepeatModes" in params
    val activationLimit = params["ActivationLimit"] == "1"
    val gameLimit = params["GameActivationLimit"] == "1"
    val additional = params["AdditionalDescription"]?.trim()
    return buildString {
        append(if (params["Chooser"] == "Opponent") "An opponent chooses " else "Choose ")
        append(modeCount(params, choiceCount, repeat))
        if (params.containsKey("Pawprint")) append(" {P} worth of modes")
        when (params["ChoiceRestriction"]) {
            "ThisGame" -> append(" that hasn't been chosen")
            "ThisTurn" -> append(" that hasn't been chosen this turn")
            "YourLastCombat" -> append(" that wasn't chosen during your last combat")
        }
        if ("Random" in params) append(" at random")
        if (repeat) append(". You may choose the same mode more than once.")
        if (activationLimit) append(". Activate only once each turn.")
        if (gameLimit) append(". Activate only once.")
        when {
            additional == null -> Unit
            "Optional" in params -> append(". ").append(additional)
            additional.startsWith(".") -> append(additional)
            additional.startsWith("where X") -> append(", ").append(additional).append(" —")
            else -> append(" ").append(additional)
        }
        if (!repeat && additional == null && !activationLimit && !gameLimit) append(" —")
    }
}

private fun modeCount(
    params: Map<String, String>,
    choiceCount: Int,
    repeat: Boolean,
): String {
    val numParam = params["CharmNum"] ?: "1"
    val minParam = params["MinCharmNum"]
    if (numParam == "X") return if (minParam == "0") "up to X" else "X"
    val fixedMin = minParam?.toIntOrNull()
    val num = numParam.toIntOrNull()?.let { if (repeat) it else minOf(it, choiceCount) } ?: fixedMin ?: 1
    val min = fixedMin ?: num
    return when {
        num == min -> Lang.getNumeral(min)
        min == 0 && num == choiceCount -> "any number"
        min == 0 -> "up to ${Lang.getNumeral(num)}"
        else -> "${Lang.getNumeral(min)} or ${if (choiceCount == 2) "both" else "more"}"
    }
}

package leyline.game.data

import forge.util.FileSection

private val RESOLUTION_GRANT_APIS = setOf("Animate", "AnimateAll")

/**
 * Ability variables that an Animate or AnimateAll effect adds to the cards it affects when it resolves.
 * The catalog publishes one hidden row per variable, and runtime identity resolves grants against the same list.
 */
fun resolutionGrantedAbilityVariables(params: Map<String, String>): List<String> =
    if ((params["DB"] ?: params["AB"] ?: params["SP"]) in RESOLUTION_GRANT_APIS) {
        params["Abilities"]
            ?.split(',')
            ?.map(String::trim)
            ?.filter(String::isNotEmpty)
            .orEmpty()
    } else {
        emptyList()
    }

/** Keyword declarations added by the same resolution effects. */
internal fun resolutionGrantedKeywords(params: Map<String, String>): List<String> =
    if ((params["DB"] ?: params["AB"] ?: params["SP"]) in RESOLUTION_GRANT_APIS) {
        params["Keywords"]
            ?.split(" & ")
            ?.map(String::trim)
            ?.filter(String::isNotEmpty)
            .orEmpty()
    } else {
        emptyList()
    }

/** Client ability category of a triggered ability's row. */
const val TRIGGER_ABILITY_CATEGORY = 2

/** Client ability category of a static or replacement ability's row. */
const val STATIC_ABILITY_CATEGORY = 3

private val CONTINUOUS_TRAITS =
    mapOf(
        "AddTrigger" to TRIGGER_ABILITY_CATEGORY,
        "AddStaticAbility" to STATIC_ABILITY_CATEGORY,
        "AddReplacementEffect" to STATIC_ABILITY_CATEGORY,
    )

private val RESOLUTION_TRAITS =
    mapOf(
        "Triggers" to TRIGGER_ABILITY_CATEGORY,
        "staticAbilities" to STATIC_ABILITY_CATEGORY,
        "Replacements" to STATIC_ABILITY_CATEGORY,
    )

/** Variables of the triggers, statics and replacements that a continuous or resolving effect gives to cards, with their category. */
fun grantedTraitVariables(params: Map<String, String>): Map<String, Int> {
    val resolves = (params["DB"] ?: params["AB"] ?: params["SP"]) in RESOLUTION_GRANT_APIS
    val (grants, separator) =
        when {
            resolves -> RESOLUTION_TRAITS to ","
            params["Mode"] == "Continuous" -> CONTINUOUS_TRAITS to " & "
            else -> return emptyMap()
        }
    return grants.entries
        .flatMap { (param, category) ->
            params[param]
                ?.split(separator)
                .orEmpty()
                .map { it.trim() to category }
        }.toMap()
}

/**
 * The rules text of a trigger, static or replacement; null for a bookkeeping one that no player reads. Forge scripts
 * one ability with two events, such as "enters or leaves", as two triggers with the same text.
 */
fun grantedTraitText(params: Map<String, String>): String? =
    (params["TriggerDescription"] ?: params["Description"])?.takeIf(String::isNotBlank)

/** [script]'s parameters as Forge keeps them on the ability it builds, so a live ability finds the row of its script. */
internal fun forgeParams(script: String): Map<String, String> =
    HashMap(FileSection.parseToMap(script, FileSection.DOLLAR_SIGN_KV_SEPARATOR))

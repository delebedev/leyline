package leyline.game.data

/** The Forge variables and catalog categories that an Effect assigns to its emblem. */
internal fun emblemAbilityVariables(param: (String) -> String?): List<Pair<String, Int>> =
    listOf("Abilities" to 1, "Triggers" to 2, "StaticAbilities" to 3, "ReplacementEffects" to 3)
        .flatMap { (field, category) -> param(field)?.split(',')?.map { it.trim() to category }.orEmpty() }
        .distinct()

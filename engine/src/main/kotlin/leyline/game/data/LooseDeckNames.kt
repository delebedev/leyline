package leyline.game.data

import java.text.Normalizer

/**
 * Deck parents for names compared by letters and digits only, in tiers: card
 * names first, then face, combined and flavor names. A key two cards share in a
 * tier stays unresolved rather than falling through to a later tier. A comma or
 * dash the entry writes must appear in the matched name (`Ransack, the Lab` is
 * not `Ransack the Lab`); a tier whose names lack it defers to the next.
 */
internal class LooseDeckNames(
    tiers: List<List<Pair<String, String>>>,
) {
    /** Key to its one parent and the names that carry it; a null parent marks a shared key. */
    private val tiers: List<Map<String, Pair<String?, List<String>>>> =
        tiers.map { named ->
            named
                .groupBy { looseKey(it.first) }
                .filterKeys(String::isNotEmpty)
                .mapValues { (_, entries) -> entries.map { it.second }.distinct().singleOrNull() to entries.map { it.first } }
        }

    /**
     * The deck parent [name] identifies, or null when none or more than one does.
     * A tier whose match lacks the entry's comma or dash defers to the next tier.
     */
    fun parentName(name: String): String? {
        val key = looseKey(name)
        val commas = name.count { it == ',' }
        val dashes = name.count(::isDash)
        for (tier in tiers) {
            val (parentName, names) = tier[key] ?: continue
            if (parentName == null) return null
            if (names.any { it.count { c -> c == ',' } >= commas && it.count(::isDash) >= dashes }) return parentName
        }
        return null
    }

    private companion object {
        /** Letters and digits only, lower case, with accents removed and `Æ` written `ae`. */
        fun looseKey(name: String): String =
            Normalizer
                .normalize(name.replace("Æ", "Ae").replace("æ", "ae"), Normalizer.Form.NFD)
                .lowercase()
                .filter(Char::isLetterOrDigit)

        fun isDash(c: Char): Boolean = c == '-' || Character.getType(c) == Character.DASH_PUNCTUATION.toInt()
    }
}

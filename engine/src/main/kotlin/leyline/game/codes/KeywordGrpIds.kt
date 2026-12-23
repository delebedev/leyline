package leyline.game.codes

/**
 * The one table of keywords and the shared ability row each one has, by Forge keyword name. A printed keyword and a
 * grant of it use the same row, so the id read off a card that prints the keyword is also the id of its grant.
 * [leyline.game.data.EvergreenKeywords] reads the same entries by id.
 */
object KeywordGrpIds {
    /**
     * Keywords a grant resolves to here. Forge Web reads this map from the source to generate its names for granted
     * rows: keep the name `table` and one `"Name" to id,` entry per line.
     */
    private val table =
        mapOf(
            "Deathtouch" to 1,
            "Double Strike" to 3,
            "First Strike" to 6,
            "Flying" to 8,
            "Haste" to 9,
            "Hexproof" to 10,
            "Lifelink" to 12,
            "Reach" to 13,
            "Trample" to 14,
            "Vigilance" to 15,
            "Protection" to 21,
            "Indestructible" to 104,
            "Menace" to 142,
        )

    /**
     * Keywords named on printed rows only; [forKeyword] does not resolve them, so a grant falls to the granting
     * card's own row. Annihilator, Ward and Toxic are the bases of numbered or costed rows, never a grant's own row.
     */
    private val printedOnly =
        mapOf(
            "Defender" to 2,
            "Flash" to 7,
            "Intimidate" to 11,
            "Shroud" to 22,
            "Fear" to 38,
            "Wither" to 81,
            "Annihilator" to 87,
            "Infect" to 91,
            "Prowess" to 137,
            "Skulk" to 143,
            "Ward" to 211,
            "Toxic" to 264,
        )

    /** Every keyword row by id, in id order. */
    val nameById: Map<Int, String> =
        (table.entries + printedOnly.entries)
            .sortedBy { it.value }
            .also { rows -> check(rows.distinctBy { it.value }.size == rows.size) { "Two keywords share an ability id" } }
            .associate { it.value to it.key }

    /** The row of a keyword in this table, granted or printed only. */
    fun rowOf(keyword: String): Int = table[keyword] ?: printedOnly.getValue(keyword)

    private val parameterized =
        mapOf(
            "Hexproof from white" to 191,
            "Hexproof from blue" to 192,
            "Hexproof from black" to 193,
            "Hexproof from red" to 194,
            "Hexproof from green" to 195,
            "Protection from white" to 185,
            "Protection from blue" to 186,
            "Protection from black" to 187,
            "Protection from red" to 188,
            "Protection from green" to 189,
        )

    fun forKeyword(keyword: String): Int? = parameterized[keyword] ?: table[keyword]

    fun forKeyword(
        title: String,
        baseKeyword: String,
    ): Int? = parameterized[title] ?: table[baseKeyword]
}

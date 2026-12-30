package leyline.game.data

import leyline.game.InMemoryCardRepository

/** Extra faces of host-supplied printings share Forge's rules and ability definitions.
 * Keep them outside the definition index so lookup by name and catalog search stay unchanged.
 */
internal class ForgePrintings {
    private data class Printing(
        val parent: Int,
        val set: String,
        val number: String,
    )

    private data class Face(
        val definition: Int,
        val row: CardData,
    )

    private val ids = mutableMapOf<Printing, Int>()
    private val faces = mutableMapOf<Int, Face>()

    fun definition(id: Int): Int = faces[id]?.definition ?: id

    fun data(id: Int): CardData? = faces[id]?.row

    fun find(
        parent: Int,
        set: String,
        number: String,
    ): Int? = ids[Printing(parent, set.uppercase(), number)]

    fun register(
        index: Int,
        parent: Int,
        set: String,
        number: String,
        rows: InMemoryCardRepository,
    ): Int {
        require(index in 0 until (LIMIT - BASE) / STRIDE && set.isNotBlank() && number.isNotBlank())
        val key = Printing(parent, set.uppercase(), number)
        val id = BASE + index * STRIDE
        ids[key]?.let {
            require(it == id) { "Printing already has a different catalog index" }
            return it
        }
        require(id !in faces) { "Printing index $index already assigned" }
        val definitions = listOf(parent) + rows.findLinkedFaces(parent)
        require(definitions.size <= STRIDE)
        val replacements = definitions.withIndex().associate { (offset, definition) -> definition to id + offset }
        val copies =
            replacements.entries.associate { (definition, alias) ->
                val row = requireNotNull(rows.findByGrpId(definition))
                alias to Face(definition, row.copy(grpId = alias, linkedFaceGrpIds = row.linkedFaceGrpIds.map(replacements::getValue)))
            }
        faces.putAll(copies)
        ids[key] = id
        return id
    }

    private companion object {
        // Between the primary card range and derived identities. Each slot includes its linked faces.
        const val BASE = 250_000_000
        const val LIMIT = 300_000_000
        const val STRIDE = 16
    }
}

package leyline.bridge.interaction

/**
 * OptionalActionMessage only. A counted question uses a fixed ID when possible and otherwise
 * carries its amount in parameter two. A recipient question names a card in that same position.
 * Consumers generate the inverse from these declarations (ADR 0024).
 */
internal object OptionalPromptCatalog {
    val gainLife = Counted(variable = 13172, fixed = mapOf(1 to 1056, 2 to 1191, 3 to 1955))
    val sacrifice = Recipient(id = 12211)
}

internal class Counted(
    val variable: Int,
    val fixed: Map<Int, Int>,
)

internal class Recipient(
    val id: Int,
)

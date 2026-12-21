package leyline.game.state

import forge.game.trigger.Trigger
import leyline.game.data.CardData
import leyline.game.data.ForgeCardRepository

/** Binds a card's printed triggers to the catalog trigger rows that describe them. */
internal object TriggerRows {
    /**
     * Row index in [slots] for each trigger definition id, or nothing when the layout does not line up.
     *
     * A catalog with one row per trigger, such as the Forge card catalog, lines up with every trigger. A trigger
     * printed for two events ("enters or dies") is scripted as a primary trigger plus a `Secondary` trigger
     * repeating its description; a catalog with one row per printed ability, such as Arena's, has one row for both.
     * A Secondary trigger without a description pairs with nothing.
     */
    fun printed(
        triggers: List<Trigger>,
        slots: List<Int>,
    ): Map<Int, Int> {
        if (slots.size == triggers.size) return triggers.zip(slots).associate { (trig, slot) -> trig.definitionId to slot }
        val primaryOf =
            triggers.associateWith { trig ->
                trig.getParam("TriggerDescription")?.takeIf { trig.isSecondary }?.let { description ->
                    triggers.singleOrNull { !it.isSecondary && it.getParam("TriggerDescription") == description }
                } ?: trig
            }
        val primaries = triggers.filter { primaryOf[it] == it }
        if (slots.size != primaries.size) return emptyMap()
        val slotOf = primaries.zip(slots).toMap()
        return triggers.associate { it.definitionId to slotOf.getValue(primaryOf.getValue(it)) }
    }

    /**
     * Row for each Saga chapter trigger's definition id. The Chapter keyword binds every chapter trigger to one row;
     * chapter rows are the trigger rows whose catalog base is the Chapter keyword, one per chapter in chapter order.
     * A catalog with another shape maps nothing and keeps the keyword's row.
     */
    fun chapters(
        triggers: Iterable<Trigger>,
        cardData: CardData,
        rowBaseId: (Int) -> Int,
    ): Map<Int, Int> {
        val chapterTriggers = triggers.filter { (it.chapter ?: 0) >= 1 }
        if (chapterTriggers.isEmpty() || cardData.abilityCategories.size != cardData.abilityIds.size) return emptyMap()
        val chapterRows =
            cardData.abilityIds
                .zip(cardData.abilityCategories)
                .filter { (row, category) ->
                    category == AbilityRegistry.TRIGGER_CATEGORY &&
                        rowBaseId(row.first) == ForgeCardRepository.CHAPTER_BASE_ID
                }.map { (row, _) -> row.first }
        if (chapterRows.size != chapterTriggers.mapTo(mutableSetOf()) { it.chapter }.size) return emptyMap()
        return chapterTriggers.associate { it.definitionId to chapterRows[it.chapter - 1] }
    }
}

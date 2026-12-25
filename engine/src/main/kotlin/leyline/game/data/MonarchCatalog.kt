package leyline.game.data

import forge.card.GamePieceType
import forge.game.card.Card
import forge.game.trigger.Trigger
import forge.game.trigger.TriggerType
import leyline.game.InMemoryCardRepository
import leyline.game.codes.SlotKind

/** Fixed GRE identities for the monarch's rules emblem. Forge supplies the live traits. */
internal object MonarchCatalog {
    const val SOURCE_GRP_ID = 108720
    const val TITLE_ID = 814532
    const val NAME = "The Monarch"
    private val triggerRows =
        linkedMapOf(
            TriggerType.Phase to 174540,
            TriggerType.DamageDone to 174647,
        )
    private val descriptions =
        listOf(
            "At the beginning of your end step, draw a card.",
            "Whenever a creature deals combat damage to you, its controller becomes the monarch.",
        )
    private const val TRIGGERED_CATEGORY = 2

    val abilityIds: List<Int> = triggerRows.values.toList()

    /** Forge keeps one such effect card per player who has been the monarch. */
    fun isMonarch(card: Card): Boolean = card.gamePieceType == GamePieceType.EFFECT && card.name == NAME && card.effectSource == null

    fun triggerGrpId(trigger: Trigger): Int? = triggerRows[trigger.mode]

    val source =
        CardData(
            grpId = SOURCE_GRP_ID,
            titleId = TITLE_ID,
            power = "",
            toughness = "",
            colors = emptyList(),
            types = emptyList(),
            subtypes = emptyList(),
            supertypes = emptyList(),
            abilityIds = abilityIds.map { it to it },
            abilityKinds = abilityIds.map { SlotKind.Intrinsic },
            abilityCategories = abilityIds.map { TRIGGERED_CATEGORY },
            manaCost = emptyList(),
        )

    fun register(rows: InMemoryCardRepository) {
        rows.registerData(source, NAME)
        abilityIds.zip(descriptions).forEach { (grpId, text) ->
            rows.registerAbilityInfo(grpId, AbilityInfo(0, emptyList(), TRIGGERED_CATEGORY))
            rows.registerAbilityLocalization(grpId, AbilityLocalization(text))
        }
    }
}

package leyline.game.data

import forge.game.card.Card
import forge.game.trigger.Trigger
import forge.game.trigger.TriggerType
import leyline.game.InMemoryCardRepository
import leyline.game.codes.SlotKind

/** Fixed GRE identities for the rules emblem. Forge supplies the live traits. */
internal object RingCatalog {
    const val SOURCE_GRP_ID = 87496
    const val NAME = "The Ring"
    private const val BEARER_RULES = 169427
    private val triggerRows =
        linkedMapOf(
            TriggerType.Attacks to 169428,
            TriggerType.AttackerBlockedByCreature to 169429,
            TriggerType.DamageDone to 169430,
        )
    private val descriptions =
        listOf(
            "Your Ring-bearer is legendary and can't be blocked by creatures with greater power.",
            "Whenever your Ring-bearer attacks, draw a card, then discard a card.",
            "Whenever your Ring-bearer becomes blocked by a creature, that creature's controller sacrifices it at end of combat.",
            "Whenever your Ring-bearer deals combat damage to a player, each opponent loses 3 life.",
        )

    fun isRing(card: Card): Boolean = card.owner?.theRing?.id == card.id

    fun earnedAbilities(card: Card): List<Int> =
        buildList {
            if (card.staticAbilities.any { it.getParam("AddType") == "Legendary" }) add(BEARER_RULES)
            val earnedTriggers = card.triggers.mapTo(mutableSetOf()) { it.mode }
            triggerRows.forEach { (trigger, grpId) -> if (trigger in earnedTriggers) add(grpId) }
        }

    fun triggerGrpId(trigger: Trigger): Int? = triggerRows[trigger.mode]

    private val abilityIds = listOf(BEARER_RULES) + triggerRows.values
    private val categories = abilityIds.map { if (it == BEARER_RULES) 3 else 2 }

    val source =
        CardData(
            grpId = SOURCE_GRP_ID,
            titleId = SOURCE_GRP_ID,
            power = "",
            toughness = "",
            colors = emptyList(),
            types = emptyList(),
            subtypes = emptyList(),
            supertypes = emptyList(),
            abilityIds = abilityIds.map { it to it },
            abilityKinds = abilityIds.map { SlotKind.Intrinsic },
            abilityCategories = categories,
            manaCost = emptyList(),
        )

    fun register(rows: InMemoryCardRepository) {
        rows.registerData(source, NAME)
        abilityIds.zip(descriptions).forEachIndexed { index, (grpId, text) ->
            rows.registerAbilityInfo(grpId, AbilityInfo(0, emptyList(), categories[index]))
            rows.registerAbilityLocalization(grpId, AbilityLocalization(text))
        }
    }
}

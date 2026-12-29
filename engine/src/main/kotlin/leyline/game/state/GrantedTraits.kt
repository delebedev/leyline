package leyline.game.state

import forge.game.CardTraitBase
import forge.game.card.Card
import forge.game.card.CardState
import forge.game.card.CardTraitChanges
import forge.game.replacement.ReplacementEffect
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbility
import forge.game.trigger.Trigger
import leyline.bridge.types.ForgeCardId
import leyline.game.data.CardData
import leyline.game.data.TRIGGER_ABILITY_CATEGORY
import leyline.game.data.forgeParams
import leyline.game.data.grantedTraitText
import leyline.game.data.grantedTraitVariables
import leyline.game.state.AbilityRemoval.Companion.hasStatic

/** One ability an effect currently gives a card, with the trait timestamp and static id that own its lifetime. */
internal class TraitGrant(
    val trait: CardTraitBase,
    val timestamp: Long,
    val staticId: Long,
) {
    val key: GrantedAbilityIds.Key
        get() =
            when (trait) {
                is SpellAbility ->
                    key(
                        generateSequence(trait) { it.originalAbility }.last().definitionId,
                        GrantedAbilityIds.Kind.Activated,
                    )
                is Trigger -> key(trait.definitionId, GrantedAbilityIds.Kind.Trigger)
                is StaticAbility -> key(trait.definitionId, GrantedAbilityIds.Kind.Static)
                else -> key((trait as ReplacementEffect).id, GrantedAbilityIds.Kind.Replacement)
            }

    private fun key(
        definitionId: Int,
        kind: GrantedAbilityIds.Kind,
    ) = GrantedAbilityIds.Key(timestamp, staticId, definitionId, kind)
}

/**
 * The rows of the triggers, statics and replacements [card] gives to cards, by their Forge parameters. A catalog that
 * does not say which ability each hidden row describes names only a sole trigger: a hidden trigger row can also
 * describe a delayed trigger, so only a card with one row and one such trigger is unambiguous.
 */
internal fun grantedTraitRows(
    card: Card,
    cardData: CardData,
    rowCategory: (Int) -> Int?,
): Map<Map<String, String>, Int> {
    if (cardData.grantedTraitIds.isNotEmpty()) return cardData.grantedTraitIds
    val row = cardData.hiddenAbilityIds.singleOrNull { rowCategory(it.first) == TRIGGER_ABILITY_CATEGORY }?.first ?: return emptyMap()
    val state = card.currentState
    val scripts = state.sVars
    val definitions =
        (state.intrinsicSpellAbilities + state.staticAbilities).map { it.originalMapParams } + scripts.values.map(::forgeParams)
    return definitions
        .flatMap { grantedTraitVariables(it).entries }
        .filter { it.value == TRIGGER_ABILITY_CATEGORY }
        .mapNotNullTo(mutableSetOf()) { scripts[it.key]?.let(::forgeParams) }
        .filter { grantedTraitText(it) != null }
        .groupBy(::grantedTraitText)
        .values
        .singleOrNull()
        ?.associateWith { row }
        .orEmpty()
}

/** Triggers an effect gave [card]. One copied from another card counts as intrinsic but is not in the recipient's catalog. */
internal fun grantedTriggerDefinitions(card: Card): Set<Int> =
    card.changedCardTraits.values().flatMapTo(mutableSetOf()) { changes ->
        (changes as? CardTraitChanges)?.getTriggers().orEmpty().map { it.definitionId }
    }

/** Abilities added to [card] by a continuous effect or by a resolved Animate effect. */
internal fun traitGrants(card: Card): List<TraitGrant> =
    card.changedCardTraits.cellSet().flatMap { cell ->
        val changes = cell.value as? CardTraitChanges ?: return@flatMap emptyList()
        val activated =
            changes.getAbilities().filter {
                it.isActivatedAbility && (it.grantorStatic != null || resolutionGrantState(it) != null)
            }
        (activated + changes.getTriggers() + changes.getStaticAbilities() + changes.getReplacements())
            .map { TraitGrant(it, cell.rowKey, cell.columnKey) }
    }

/**
 * The defining card state of an ability that a resolved effect added, such as Animate's `Abilities`.
 * Forge rebinds the host to the recipient but keeps the state whose variables define the ability.
 */
internal fun resolutionGrantState(ability: SpellAbility): CardState? =
    ability.cardState?.takeIf {
        !ability.isIntrinsic && ability.originalAbility == null && ability.grantorStatic == null && ability.keyword == null
    }

internal data class GrantedTrait(
    val abilityGrpId: Int,
    val source: Card,
    /** The card whose own ability the grant copies, when it copies one. */
    val copiedFrom: Card? = null,
)

/**
 * The row of a trigger, static or replacement an effect gave [card]. An ability defined by the granting card's
 * script has a row in that card's catalog; one copied from another card, as Koh, the Face Stealer does, keeps
 * that card's row. An ability neither catalog names has no row.
 */
internal fun resolveGrantedTrait(
    card: Card,
    trait: CardTraitBase,
    cardDataLookup: (Card) -> CardData?,
    registryLookup: (Card, CardData?) -> AbilityRegistry?,
): GrantedTrait? {
    val definer = trait.cardState?.card?.let(AbilityRegistry::catalogHost) ?: return null
    val registry = registryLookup(definer, cardDataLookup(definer)) ?: return null
    registry.grantedTraitIds[trait.originalMapParams]?.let { return GrantedTrait(it, definer) }
    if (definer.id == card.id) return null
    return registry.copiedTraitGrpId(trait)?.let { GrantedTrait(it, card, definer) }
}

/** The row of a trigger that an effect gave [card], for the ability it puts on the stack. */
internal fun grantedTriggerGrpId(
    card: Card,
    trigger: Trigger,
    cardDataLookup: (Card) -> CardData?,
    registryLookup: (Card, CardData?) -> AbilityRegistry?,
): Int? = resolveGrantedTrait(card, trigger, cardDataLookup, registryLookup)?.abilityGrpId

/**
 * The card whose effect gives this ability. A copy's static keeps the state of the card it copied, so [definer], whose
 * catalog names the row, gives the ability only while it has the granting static itself.
 */
private fun TraitGrant.giver(
    recipient: Card,
    definer: Card,
): Card {
    val state = trait.cardState.card
    if (staticId == 0L || state.hasStatic(staticId)) return definer
    return AbilityRemoval.staticHost(recipient, staticId)?.let(AbilityRegistry::catalogHost) ?: definer
}

/** Grant facts for [grants], the triggers, statics and replacements that effects currently give [card]. */
internal fun grantedTraitEntries(
    card: Card,
    grants: List<TraitGrant>,
    recipientIds: GrantedAbilityIds?,
    cardDataLookup: (Card) -> CardData?,
    registryLookup: (Card, CardData?) -> AbilityRegistry?,
): List<EffectProjectionFacts.GrantedAbilityEntry> =
    grants
        .filter { grantedTraitText(it.trait.originalMapParams) != null }
        .mapNotNull { grant ->
            val (row, source, original) =
                resolveGrantedTrait(card, grant.trait, cardDataLookup, registryLookup) ?: return@mapNotNull null
            grant to
                EffectProjectionFacts.GrantedAbilityEntry(
                    ForgeCardId(card.id),
                    grant.timestamp,
                    grant.staticId,
                    row,
                    uniqueAbilityId = 0,
                    ForgeCardId((if (original == null) grant.giver(card, source) else source).id),
                    original?.let { ForgeCardId(it.id) },
                    grant.trait.isManaAbility,
                )
        }
        // Forge builds Ward, or one ability that triggers on two events, as several triggers with one text.
        .distinctBy { (grant, entry) -> entry.copy(abilityGrpId = 0) to grantedTraitText(grant.trait.originalMapParams) }
        .mapNotNull { (grant, entry) -> recipientIds?.let { entry.copy(uniqueAbilityId = it.idFor(grant.key)) } }

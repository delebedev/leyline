package leyline.game.mapping

import leyline.game.data.CardData
import leyline.game.data.CardRepository
import leyline.game.data.KeywordAbilityIds

/** Narrow read-only card metadata used by state projection. */
class ProjectionCardReferences internal constructor(
    private val cards: CardRepository,
) {
    /** The ability that made the choice a permanent remembers, as `LinkInfo` names it. */
    fun choiceSourceAbilityGrpId(data: CardData?): Int? = data?.let(cards::findChoiceAbilityGrpId)

    /** A permanent's first static ability: an enters-with-payment replacement's row. */
    fun firstStaticAbilityGrpId(data: CardData?): Int? =
        data
            ?.abilityIds
            ?.firstOrNull { (abilityGrpId, _) -> cards.findAbilityInfo(abilityGrpId)?.category == STATIC_ABILITY_CATEGORY }
            ?.first

    fun cardDataByName(cardName: String): CardData? = cards.findGrpIdByName(cardName)?.let(cards::findByGrpId)

    fun hasTraining(grpId: Int): Boolean = cards.findKeywordAbilityGrpId(grpId, KeywordAbilityIds.TRAINING) != null

    fun isBackupAbility(
        sourceGrpId: Int,
        abilityGrpId: Int,
    ): Boolean = cards.findKeywordAbilityGrpId(sourceGrpId, KeywordAbilityIds.BACKUP) == abilityGrpId

    fun targetSpecAbilityGrpId(cardName: String): Int = targetSpecAbilityGrpId(cards.findGrpIdByName(cardName) ?: 0)

    /** Spell-effect ability of a card, used for a TargetSpec whose targeting ability is unresolved. */
    fun targetSpecAbilityGrpId(cardGrpId: Int): Int {
        if (cardGrpId == 0) return 0
        val card = cards.findByGrpId(cardGrpId) ?: return cardGrpId
        return card.abilityIds
            .firstOrNull { (abilityGrpId, _) -> cards.findAbilityInfo(abilityGrpId)?.category == SPELL_EFFECT_CATEGORY }
            ?.first
            ?: card.abilityIds.firstOrNull()?.first
            ?: cardGrpId
    }

    /** A spell grant can name a catalog effect only if that source has exactly one such row. */
    fun soleSpellEffectAbilityGrpId(cardGrpId: Int): Int? {
        val data = cards.findByGrpId(cardGrpId) ?: return null
        if (data.abilityIds.size != data.abilityCategories.size) return null
        return data.abilityIds
            .zip(data.abilityCategories)
            .singleOrNull { (_, category) -> category == SPELL_EFFECT_CATEGORY }
            ?.first
            ?.first
    }

    fun collectEvidenceAbilityGrpId(cardName: String): Int {
        val grpId = cards.findGrpIdByName(cardName) ?: return 0
        val data = cards.findByGrpId(grpId) ?: return 0
        return data.abilityIds
            .firstOrNull { (abilityGrpId, _) ->
                val info = cards.findAbilityInfo(abilityGrpId)
                info?.category == COLLECT_EVIDENCE_CATEGORY && info.subCategory == COLLECT_EVIDENCE_SUBCATEGORY
            }?.first ?: 0
    }

    /** True for the card-database row used by Case solve trigger abilities. */
    fun isCaseSolveTrigger(abilityGrpId: Int): Boolean =
        cards.findAbilityInfo(abilityGrpId)?.let { info ->
            info.category == TRIGGERED_ABILITY_CATEGORY && info.subCategory == CASE_SOLVE_SUBCATEGORY
        } == true

    fun decayedCleanupGrpId(grpId: Int): Int? {
        if (cards.findKeywordAbilityGrpId(grpId, KeywordAbilityIds.DECAYED) == null) return null
        return cards.findHiddenTriggeredAbilityGrpId(grpId)
    }

    private companion object {
        const val TRIGGERED_ABILITY_CATEGORY = 2
        const val CASE_SOLVE_SUBCATEGORY = 27
        const val STATIC_ABILITY_CATEGORY = 3
        const val COLLECT_EVIDENCE_CATEGORY = 5
        const val COLLECT_EVIDENCE_SUBCATEGORY = 29
        const val SPELL_EFFECT_CATEGORY = 4
    }
}

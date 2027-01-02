package leyline.game.mapping

import leyline.game.data.CardData
import leyline.game.data.CardRepository
import leyline.game.data.KeywordAbilityIds
import leyline.game.data.soleSpellEffectRow
import leyline.game.data.spellEffectRows

/** Narrow read-only card metadata used by state projection. */
class ProjectionCardReferences internal constructor(
    private val cards: CardRepository,
) {
    /** The ability that made the choice a permanent remembers, as `LinkInfo` names it. */
    fun choiceSourceAbilityGrpId(
        data: CardData?,
        requireEntryChoice: Boolean = false,
    ): Int? = data?.let { cards.findChoiceAbilityGrpId(it, requireEntryChoice) }

    /** A permanent's first static ability: an enters-with-payment replacement's row. */
    fun firstStaticAbilityGrpId(data: CardData?): Int? =
        data
            ?.abilityIds
            ?.firstOrNull { (abilityGrpId, _) -> cards.findAbilityInfo(abilityGrpId)?.category == STATIC_ABILITY_CATEGORY }
            ?.first

    fun cardDataByName(cardName: String): CardData? = cards.findGrpIdByName(cardName)?.let(cards::findByGrpId)

    fun titleId(name: String): Int? = cardDataByName(name)?.titleId?.takeIf { it > 0 }

    fun hasTraining(grpId: Int): Boolean = cards.findKeywordAbilityGrpId(grpId, KeywordAbilityIds.TRAINING) != null

    fun isBackupAbility(
        sourceGrpId: Int,
        abilityGrpId: Int,
    ): Boolean = cards.findKeywordAbilityGrpId(sourceGrpId, KeywordAbilityIds.BACKUP) == abilityGrpId

    /** A spell grant can name a catalog effect only if that source has exactly one such row. */
    fun soleSpellEffectAbilityGrpId(cardGrpId: Int): Int? = cards.findByGrpId(cardGrpId)?.soleSpellEffectRow()

    /** Multi-clause spells name the land-play clause, not the draw or targeting clause. */
    fun additionalLandSpellEffectGrpId(cardGrpId: Int): Int? =
        cards
            .findByGrpId(cardGrpId)
            ?.spellEffectRows()
            ?.singleOrNull { row ->
                cards.findAbilityLocalization(row)?.text?.let(EXTRA_LAND_CLAUSE::containsMatchIn) == true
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
        val EXTRA_LAND_CLAUSE = Regex("""\bplay an additional land this turn\b""", RegexOption.IGNORE_CASE)
        const val TRIGGERED_ABILITY_CATEGORY = 2
        const val CASE_SOLVE_SUBCATEGORY = 27
        const val STATIC_ABILITY_CATEGORY = 3
        const val COLLECT_EVIDENCE_CATEGORY = 5
        const val COLLECT_EVIDENCE_SUBCATEGORY = 29
    }
}

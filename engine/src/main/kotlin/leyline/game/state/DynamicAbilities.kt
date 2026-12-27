package leyline.game.state

import forge.game.card.Card
import forge.game.keyword.Keyword
import forge.game.keyword.KeywordInterface
import forge.game.spellability.AlternativeCost
import forge.game.spellability.SpellAbility
import leyline.bridge.getAllCastableAbilities
import leyline.bridge.types.ForgeCardId
import leyline.game.data.KeywordAbilityIds

/** Match-local definition names. Only a live Forge grant can supply an offer. */
internal class DynamicAbilities {
    private data class Grant(
        val card: ForgeCardId,
        val incarnation: Long,
        val timestamp: Long,
        val staticId: Long,
        val index: Long,
    )

    private val definitions = mutableMapOf<Grant, Int>()

    // protocol: DynamicAbility.per-card
    @Synchronized
    private fun id(
        card: Card,
        timestamp: Long,
        staticId: Long,
        keyword: KeywordInterface,
    ): Int {
        val key = Grant(ForgeCardId(card.id), card.gameTimestamp, timestamp, staticId, keyword.idx)
        return definitions.getOrPut(key) { 1_000_001 + definitions.size }
    }

    fun flashbackId(sa: SpellAbility): Int? {
        val card = sa.hostCard
        val keyword = sa.keyword ?: return null
        val cell =
            card.changedCardKeywords.cellSet().singleOrNull { change ->
                change.value.keywords.any { it === keyword }
            } ?: return null
        return id(card, cell.rowKey, cell.columnKey, keyword)
    }

    /** Include grants even outside the recipient's timing window. Forge supplies the keyword's mana cost. */
    fun graveyardEntries(card: Card): List<EffectProjectionFacts.KeywordEntry> {
        if (card.changedCardKeywords.isEmpty) return emptyList()
        val spells by lazy { getAllCastableAbilities(card, card.owner, checkTiming = false) }
        return card.changedCardKeywords.cellSet().flatMap { cell ->
            cell.value.keywords.filter { it.keyword == Keyword.FLASHBACK }.mapNotNull { keyword ->
                val spell =
                    spells.firstOrNull { it.alternativeCost == AlternativeCost.Flashback && it.keyword === keyword }
                        ?: return@mapNotNull null
                val cost = spell.payCosts.totalMana
                if (cost.isNoCost) return@mapNotNull null
                EffectProjectionFacts.KeywordEntry(
                    forgeCardId = ForgeCardId(card.id),
                    timestamp = cell.rowKey,
                    staticId = cell.columnKey,
                    keyword = keyword.title,
                    affectorForgeCardId = keyword.static?.hostCard?.let { ForgeCardId(it.id) },
                    abilityGrpId = id(card, cell.rowKey, cell.columnKey, keyword),
                    dynamic = DynamicKeyword(KeywordAbilityIds.FLASHBACK, cost.simpleString.replace("}{", "o").replace("{", "{o")),
                )
            }
        }
    }
}

data class DynamicKeyword(
    val baseGrpId: Int,
    val cost: String,
)

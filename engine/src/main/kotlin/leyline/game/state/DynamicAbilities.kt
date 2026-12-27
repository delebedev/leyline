package leyline.game.state

import forge.card.CardStateName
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
        val face: CardStateName?,
    )

    private data class LiveGrant(
        val timestamp: Long,
        val staticId: Long,
        val keyword: KeywordInterface,
    )

    private val definitions = mutableMapOf<Grant, Int>()

    // protocol: DynamicAbility.per-card
    @Synchronized
    private fun id(
        card: Card,
        grant: LiveGrant,
        face: CardStateName?,
    ): Int {
        val key = Grant(ForgeCardId(card.id), card.gameTimestamp, grant.timestamp, grant.staticId, grant.keyword.idx, face)
        return definitions.getOrPut(key) { 1_000_001 + definitions.size }
    }

    fun flashbackId(sa: SpellAbility): Int? {
        val grant = liveFlashbackGrant(sa, flashbackGrants(sa.hostCard)) ?: return null
        return id(sa.hostCard, grant, splitFlashbackFace(sa))
    }

    /** Include grants even outside the recipient's timing window. Forge supplies the keyword's mana cost. */
    fun graveyardEntries(card: Card): List<EffectProjectionFacts.KeywordEntry> {
        val grants = flashbackGrants(card)
        if (grants.isEmpty()) return emptyList()
        return getAllCastableAbilities(card, card.owner, checkTiming = false)
            .mapNotNull { spell ->
                val grant = liveFlashbackGrant(spell, grants) ?: return@mapNotNull null
                val cost = spell.payCosts.totalMana
                if (cost.isNoCost) return@mapNotNull null
                EffectProjectionFacts.KeywordEntry(
                    forgeCardId = ForgeCardId(card.id),
                    timestamp = grant.timestamp,
                    staticId = grant.staticId,
                    keyword = grant.keyword.title,
                    affectorForgeCardId =
                        grant.keyword.static
                            ?.hostCard
                            ?.let { ForgeCardId(it.id) },
                    abilityGrpId = id(card, grant, splitFlashbackFace(spell)),
                    dynamic = DynamicKeyword(KeywordAbilityIds.FLASHBACK, cost.simpleString.replace("}{", "o").replace("{", "{o")),
                )
            }.distinctBy { it.abilityGrpId }
    }

    private fun flashbackGrants(card: Card): List<LiveGrant> =
        card.changedCardKeywords.cellSet().flatMap { cell ->
            cell.value.keywords
                .filter { it.keyword == Keyword.FLASHBACK }
                .map { LiveGrant(cell.rowKey, cell.columnKey, it) }
        }

    private fun liveFlashbackGrant(
        sa: SpellAbility,
        grants: List<LiveGrant>,
    ): LiveGrant? {
        if (sa.alternativeCost != AlternativeCost.Flashback) return null
        val keyword = sa.keyword?.takeUnless { it.isIntrinsic } ?: return null
        grants.firstOrNull { it.keyword === keyword }?.let { return it }

        // The alternate face host copies both the keyword and its grant table.
        // The copied cell's timestamp distinguishes identical temporary grants.
        val origin =
            keyword.hostCard
                ?.takeUnless { it === sa.hostCard }
                ?.let(::flashbackGrants)
                ?.singleOrNull { it.keyword === keyword }
        return grants.singleOrNull {
            (origin == null || it.timestamp == origin.timestamp && it.staticId == origin.staticId) &&
                it.keyword.idx == keyword.idx &&
                it.keyword.static?.id == keyword.static?.id &&
                it.keyword.original == keyword.original
        }
    }
}

/** A granted flashback definition has the cost of one selected split face. */
internal fun splitFlashbackFace(sa: SpellAbility): CardStateName? =
    sa.cardStateName
        ?.takeIf { it == CardStateName.LeftSplit || it == CardStateName.RightSplit }
        ?.takeIf { sa.alternativeCost == AlternativeCost.Flashback && sa.keyword?.isIntrinsic == false }

data class DynamicKeyword(
    val baseGrpId: Int,
    val cost: String,
)

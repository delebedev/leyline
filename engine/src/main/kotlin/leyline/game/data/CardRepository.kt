package leyline.game.data

import forge.game.card.Card
import forge.game.card.CardState
import forge.game.keyword.KeywordInterface
import forge.game.spellability.SpellAbility
import leyline.bridge.types.AbilityIdentitySource
import leyline.bridge.types.AbilityLookup
import leyline.bridge.types.AbilityLookupMiss
import leyline.bridge.types.isManaSymbolToken
import leyline.bridge.types.manaTokensToPairs
import leyline.bridge.types.summedByColor
import leyline.game.codes.KeywordGrpIds
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import kotlin.collections.iterator

/**
 * Read-only card metadata used by GRE projection and embedding hosts.
 *
 * [SqliteCardRepository] preserves native-client identities from [ClientCardDatabase].
 * [ForgeCardRepository] provides catalog-scoped identities from Forge definitions.
 * Tests use [leyline.game.InMemoryCardRepository] with fixture data.
 */
interface CardRepository {
    fun findByGrpId(grpId: Int): CardData?

    fun findNameByGrpId(grpId: Int): String?

    fun findGrpIdByName(name: String): Int?

    /**
     * Catalog identity for a dynamically granted keyword definition, such as `Ward:1` granted by
     * [sourceGrpId], when supported.
     *
     * The answer is one of the source's hidden ability rows with the keyword's base id. The granted
     * cost must be mana and match one row's mana cost exactly; hybrid and Phyrexian symbols count for
     * nothing on either side, as rows are registered. Ward rows keep their cost, mana or otherwise,
     * only in their text and carry no mana cost; for Ward with no costed candidate, the source's
     * single Ward row is the answer, and several resolve to null rather than a guess.
     */
    fun findGrantedKeywordAbilityGrpId(
        sourceGrpId: Int,
        keyword: String,
    ): Int? {
        val parts = keyword.split(":")
        val baseId = KeywordAbilityIds.fromForgeCostedKeywordName(parts.first()) ?: return null
        val cost = parts.getOrNull(1) ?: return null
        val candidates =
            findByGrpId(sourceGrpId)
                ?.hiddenAbilityIds
                ?.mapNotNull { (id, _) -> findAbilityInfo(id)?.takeIf { it.baseId == baseId }?.let { id to it } }
                .orEmpty()
        if (KeywordAbilityIds.keepsCostInTextOnly(baseId) && candidates.none { (_, info) -> info.manaCost.isNotEmpty() }) {
            return candidates.singleOrNull()?.first
        }

        val tokens = cost.split(Regex("\\s+"))
        if (!tokens.all(::isManaSymbolToken)) return null
        // Rows read their cost with the same tokenizer, so hybrid and Phyrexian symbols count for nothing on both sides.
        val mana = manaTokensToPairs(tokens).toMap()
        return candidates.singleOrNull { (_, info) -> info.manaCost.summedByColor().toMap() == mana }?.first
    }

    /** Deck-entry lookup. Repositories may accept exact catalog aliases while returning the deck-legal parent. */
    fun findDeckGrpIdByName(name: String): Int? = findGrpIdByName(name)

    fun findDeckGrpIdByNameAndSet(
        name: String,
        setCode: String,
    ): Int? = findGrpIdByNameAndSet(name, setCode) ?: findDeckGrpIdByName(name)

    /** Exact deck printing. A miss leaves fallback policy to the importer. */
    fun findPrintingGrpId(
        name: String,
        setCode: String,
        collectorNumber: String,
    ): Int? = null

    /** Names that identify one primary card in catalog search. */
    fun findNamesByGrpId(grpId: Int): List<String> = listOfNotNull(findNameByGrpId(grpId))

    /** Like [findGrpIdByName] but includes secondary faces and derived forms. */
    fun findGrpIdByNameAnyFace(name: String): Int? = findGrpIdByName(name)

    /** Title of an overwritten name. Some effect-defined titles have no card definition. */
    fun findTitleIdForOverwrittenName(name: String): Int? =
        when (name) {
            "Legitimate Businessperson" -> 567965
            else -> findGrpIdByNameAnyFace(name)?.let(::findByGrpId)?.titleId?.takeIf { it > 0 }
        }

    /** Token-only name lookup. Forge often appends " Token" to the DB display name. */
    fun findTokenGrpIdByName(name: String): Int? = null

    /** Exact token-script lookup for repositories whose token identities are definition-backed. */
    fun findTokenGrpIdByScript(script: String): Int? = null

    /** The token script a token identity was defined by, or null for a card or a repository without scripts. */
    fun findTokenScript(grpId: Int): String? = null

    fun findGrpIdByNameAndSet(
        name: String,
        setCode: String,
    ): Int? = findGrpIdByName(name)

    /** All non-token, primary-card grpIds in the database. */
    fun findAllGrpIds(): List<Int>

    /**
     * Look up modal options for a card. Returns the parent ability grpId
     * and list of child option grpIds from the Abilities table's ModalChildIds column.
     * Returns null if the card has no modal abilities.
     */
    fun lookupModalOptions(cardGrpId: Int): ModalAbilityInfo? = null

    /** Linked face grpIds for multi-face cards and derived forms. */
    fun findLinkedFaces(grpId: Int): List<Int> = findByGrpId(grpId)?.linkedFaceGrpIds ?: emptyList()

    /** The one face linked to [parentGrpId] that is named [faceName], or null. */
    fun findLinkedFaceByName(
        parentGrpId: Int,
        faceName: String,
    ): Int? = findLinkedFaces(parentGrpId).singleOrNull { findNameByGrpId(it) == faceName }

    /**
     * Look up one ability's GRE metadata.
     *
     * Returns null if the repository does not carry ability data or the row is absent.
     */
    fun findAbilityInfo(abilityGrpId: Int): AbilityInfo? = null

    /**
     * The ability that makes a choice the permanent remembers, such as "As this
     * enters, choose a creature type" (CR 607), or null when none is known.
     * [requireEntryChoice] requires positive identification of the chooser.
     * The legacy lookup uses the card's first static as a positional fallback.
     */
    fun findChoiceAbilityGrpId(
        data: CardData,
        requireEntryChoice: Boolean = false,
    ): Int? {
        if (requireEntryChoice) return null
        return data.abilityIds
            .firstOrNull { (abilityGrpId, _) ->
                findAbilityInfo(abilityGrpId)?.category == STATIC_ABILITY_CATEGORY
            }?.first
    }

    /** Raw localized text and owned cost metadata for one ability row. */
    fun findAbilityLocalization(abilityGrpId: Int): AbilityLocalization? = null

    /** Per-card row for a script-defined alternative cost without a keyword BaseId. */
    fun findGenericAlternativeCostAbilityGrpId(cardGrpId: Int): Int? =
        findByGrpId(cardGrpId)
            ?.abilityIds
            ?.map { it.first }
            ?.singleOrNull {
                val info = findAbilityInfo(it)
                info?.category == 8 && info.baseId == 0
            }

    /**
     * Keyword presence lookup. [keywordAbilityId] is one of the well-known
     * ability identifiers from [KeywordAbilityIds]. Returns the per-card
     * ability grpId that represents the keyword, or null when the card
     * doesn't carry it.
     *
     * Two shapes are checked, in order:
     * 1. **Direct match**: the well-known id appears verbatim in
     *    `card.abilityIds`. Used for cost-uniform keywords (Prowess, Haste,
     *    etc.) where every card with the keyword references the same shared
     *    ability id.
     * 2. **BaseId chain**: an ability on the card has `BaseId =
     *    keywordAbilityId`. Used for alt-cost keywords (Warp, Sneak,
     *    Flashback, Madness) where each printing has its own ability row
     *    with a per-printing mana cost, all chained to the keyword's
     *    well-known base id.
     */
    fun findKeywordAbilityGrpId(
        cardGrpId: Int,
        keywordAbilityId: Int,
    ): Int? {
        val data = findByGrpId(cardGrpId) ?: return null
        // Direct match
        for ((abilityGrpId, _) in data.abilityIds) {
            if (abilityGrpId == keywordAbilityId) return abilityGrpId
        }
        // BaseId chain
        for ((abilityGrpId, _) in data.abilityIds) {
            val info = findAbilityInfo(abilityGrpId) ?: continue
            if (info.baseId == keywordAbilityId) return abilityGrpId
        }
        return null
    }

    /**
     * Hidden ability grpId of the first **triggered** ability
     * ([Abilities.Category] == 2) on [cardGrpId]. Robust against cards with
     * multiple hidden entries where the cleanup row isn't first — e.g.
     * Zurgo, Thunder's Decree pairs its Mobilize cleanup (Category=2,
     * id=189933) with a static "can't be sacrificed" (Category=3, id=188976);
     * filtering on category picks the cleanup deterministically regardless
     * of ordering.
     *
     * Returns null if no candidate has [AbilityInfo.category] == 2 — every
     * production source carries Category, and tests must register matching
     * [AbilityInfo] for any hidden cleanup id they exercise.
     */
    fun findHiddenTriggeredAbilityGrpId(cardGrpId: Int): Int? {
        val data = findByGrpId(cardGrpId) ?: return null
        for ((abilityGrpId, _) in data.hiddenAbilityIds) {
            val info = findAbilityInfo(abilityGrpId) ?: continue
            if (info.category == 2) return abilityGrpId
        }
        return null
    }

    /**
     * Token grpId produced by [sourceGrpId].
     * Named lookups require a matching token even when the source has only one
     * linked token. Granted abilities may create a different token kind.
     * Unnamed lookups resolve only a single unambiguous link.
     */
    fun tokenGrpIdForCard(
        sourceGrpId: Int,
        tokenName: String? = null,
    ): Int? {
        val data = findByGrpId(sourceGrpId) ?: return null
        val tokens = data.tokenGrpIds
        if (tokens.isEmpty()) return null
        if (tokenName == null) return tokens.values.singleOrNull()
        // Forge names tokens "Rat Token", client DB uses "Rat" — try both
        val normalized = tokenName.removeSuffix(" Token")
        for ((_, tokenGrpId) in tokens) {
            val name = findNameByGrpId(tokenGrpId) ?: continue
            if (name == tokenName || name == normalized) return tokenGrpId
        }
        return null
    }
}

/**
 * Modal ability info: parent ability grpId and list of child option grpIds.
 * Used for CastingTimeOptionsReq (modal ETB, modal cast, etc.).
 */
data class ModalAbilityInfo(
    val parentGrpId: Int,
    val childGrpIds: List<Int>,
)

/**
 * Single row from the client's Abilities table. Minimal fields needed to
 * disambiguate keyword alt-cost rows (Warp, Sneak, …) within a card and to
 * filter hidden delayed-trigger abilities by kind.
 *
 * @param category from the client card-DB `Abilities.Category` column.
 *   Observed values: 1 = Activated, 2 = Triggered, 3 = Static/Replacement,
 *   4 = SpellEffect, 8 = AlternativeCost. Defaults to 0 (unknown) for
 *   synthetic test data and rows the production repo couldn't load.
 * @param numericAid from the client card-DB `Abilities.NumericAid` column. [NUMERIC_AID_DAMAGE]
 *   marks an ability whose stack object carries a `PredictedDirectDamage` row.
 */
data class AbilityInfo(
    val baseId: Int,
    val manaCost: List<Pair<ManaColor, Int>>,
    val category: Int = 0,
    val subCategory: Int = 0,
    val numericAid: Int = 0,
) {
    companion object {
        const val NUMERIC_AID_DAMAGE = 1
    }
}

/**
 * @param declaration the Forge keyword declaration a keyword row comes from, such as `Ward:2`.
 *   [text] holds the player-facing text instead, so a consumer that rebuilds the Forge keyword
 *   reads this. The Forge catalog sets it on every keyword row: keywords a card or token
 *   declares and keywords a continuous effect grants. Null on every other row and on rows from
 *   repositories that do not read Forge scripts.
 */
data class AbilityLocalization(
    val text: String,
    val manaCost: List<Pair<ManaColor, Int>> = emptyList(),
    val keyword: String? = null,
    val declaration: String? = null,
    /** Printed mana ability costs for display. The offered action owns the current mana fee. */
    val tapsSource: Boolean = false,
    val otherActivationCost: String? = null,
    /** Printed loyalty label, without any changes to the price in play. */
    val loyaltyCost: String? = null,
    val roomName: String? = null,
    /** A keyword's title without its printed mana cost, for display alongside the live cost. */
    val keywordTitle: String? = null,
    /** A modal child's title, separate from the effect in [text]. */
    val modeTitle: String? = null,
)

/**
 * Well-known keyword ability identifiers from the client's `Abilities` table.
 *
 * Two shapes mix here, both consumed by [CardRepository.findKeywordAbilityGrpId]:
 *
 * - **Direct ability ids** (Prowess, Haste, …) — the integer is itself the
 *   ability id and appears verbatim in `Cards.AbilityIds` for every card
 *   carrying the keyword. Cost-uniform keywords land here.
 * - **BaseId chain** (Warp, Sneak, Flashback, Madness) — per-printing
 *   ability rows have varying mana costs but share a `BaseId` pointing at
 *   the keyword's definition row. The integer here is that shared base.
 *
 * Extend when a mapper/resolver layer needs to address another keyword.
 * Identify the integer by inspecting a sample card's fixture YAML or
 * querying the client's `Abilities` / `Localizations_enUS` tables.
 */
object KeywordAbilityIds {
    // Direct ability ids — well-known shared row used verbatim per card.
    const val CONVOKE = 52
    const val DELVE = 67
    const val CONSPIRE = 79
    const val BARGAIN = 303

    // Ids from KeywordGrpIds are fields, so the by-name lookups over this object still find them.
    @JvmField val HASTE = KeywordGrpIds.rowOf("Haste")
    const val WARD_TWO = 141939

    /** BaseId shared by every Ward row; each printing's row carries its own cost. */
    @JvmField val WARD = KeywordGrpIds.rowOf("Ward")

    @JvmField val PROWESS = KeywordGrpIds.rowOf("Prowess")
    const val IMPROVISE = 157
    const val TRAINING = 220
    const val EXERT = 162
    const val ENLIST = 261
    const val STATION = 373
    const val FIREBENDING = 379
    const val TEAMWORK = 412
    const val WATERBEND = 8100003
    const val RECONFIGURE_ATTACH = 243
    const val RECONFIGURE_UNATTACH = 244

    // Payment-action row used by Convoke's mana-substitution MakePayment actions.
    const val CONVOKE_PAYMENT = 172

    // BaseId roots — each printing has its own ability row chaining to this.
    const val KICKER = 34
    const val ENTWINE = 43
    const val CASUALTY = 241
    const val OFFSPRING = 341
    const val GIFT = 342
    const val FLASHBACK = 35
    const val MADNESS = 36
    const val MORPH = 37

    // Megamorph is a variant of morph (CR 702.37b) and shares its base row.
    const val MEGAMORPH = MORPH
    const val SUSPEND = 63
    const val RETRACE = 82
    const val EVOKE = 75
    const val OVERLOAD = 97
    const val EMERGE = 147
    const val JUMP_START = 170
    const val SPECTACLE = 174
    const val SURGE = 356
    const val MENTOR = 171
    const val ESCAPE = 199
    const val MUTATE = 203
    const val FORETELL = 208
    const val DECAYED = 214
    const val DISTURB = 215
    const val CLEAVE = 221
    const val BLITZ = 240
    const val DASH = 274
    const val DISGUISE = 307

    /** Cloak: named by a cloaked card's FaceDown row and its mana-cost turn-face-up offer. */
    const val CLOAK = 314
    const val MANIFEST_DREAD = 351
    const val IMPENDING = 352
    const val HARMONIZE = 362
    const val PLOT = 328
    const val BACKUP = 287
    const val MOBILIZE = 363
    const val WARP = 371
    const val MAYHEM = 383
    const val SNEAK = 394
    const val PARADIGM = 405
    const val BEAM_ME_UP = 421
    const val RECONFIGURE = 237
    const val AIRBEND = 8100006

    // Triggered ability rows used by delayed keyword effects.
    const val WARP_DELAYED_TRIGGER = 372
    const val PARADIGM_DELAYED_TRIGGER = 205572

    // Single-row shared keyword ability ids (BaseId=0, every card references the same Id).
    const val CASCADE = 86

    /**
     * Resolve a Forge `AlternativeCost.name` (uppercase enum name like
     * `"WARP"`, `"FORETOLD"`, `"PLOTTED"`) to the keyword's ability id.
     * Also accepts designation names (`"PLOTTED"`) and the keyword's bare
     * form (`"PLOT"`) so cast-rail callers and designation-tag callers
     * resolve to the same integer. Returns null when the keyword isn't
     * mapped yet.
     */
    private val FORGE_ALT_COST_KEYWORD_IDS =
        mapOf(
            "WARP" to WARP,
            "SNEAK" to SNEAK,
            "OVERLOAD" to OVERLOAD,
            "EVOKE" to EVOKE,
            "BLITZ" to BLITZ,
            "DASH" to DASH,
            "EMERGE" to EMERGE,
            "SPECTACLE" to SPECTACLE,
            "SURGE" to SURGE,
            "HARMONIZE" to HARMONIZE,
            "JUMPSTART" to JUMP_START,
            "JUMP_START" to JUMP_START,
            "JUMP-START" to JUMP_START,
            "FLASHBACK" to FLASHBACK,
            "MADNESS" to MADNESS,
            "MAYHEM" to MAYHEM,
            "PLOT" to PLOT,
            "PLOTTED" to PLOT,
            "FORETELL" to FORETELL,
            "FORETOLD" to FORETELL,
            "DISTURB" to DISTURB,
            "ESCAPE" to ESCAPE,
            "MUTATE" to MUTATE,
            "CLEAVE" to CLEAVE,
            "IMPENDING" to IMPENDING,
            "MOBILIZE" to MOBILIZE,
            "DISGUISE" to DISGUISE,
            "PARADIGM" to PARADIGM,
            "BEAMMEUP" to BEAM_ME_UP,
            "BEAM ME UP" to BEAM_ME_UP,
        )

    fun fromForgeAltCostName(name: String): Int? = FORGE_ALT_COST_KEYWORD_IDS[name.uppercase()]

    /** Keywords whose Forge parameter is a cost but which are not alternative costs, such as `Ward:1`. */
    private val FORGE_COSTED_KEYWORD_IDS = mapOf("WARD" to WARD)

    /** BaseId for a Forge keyword whose parameter is a mana cost: an alternative cost or a costed keyword. */
    fun fromForgeCostedKeywordName(name: String): Int? = fromForgeAltCostName(name) ?: FORGE_COSTED_KEYWORD_IDS[name.uppercase()]

    /** Keywords whose client ability rows state their cost only in text, with no mana cost. */
    fun keepsCostInTextOnly(baseId: Int): Boolean = baseId == WARD
}

/** Use the granted keyword definition retained by Forge across casting and resolution. */
internal fun CardRepository.grantedKeywordAbilityGrpId(sa: SpellAbility): Int? = lookupGrantedKeywordAbility(sa)?.valueOrNull()

/**
 * The catalog row for a keyword granted by a static, a copy exception, or a resolved effect;
 * null when no granted keyword lookup applies.
 */
internal fun CardRepository.lookupGrantedKeywordAbility(sa: SpellAbility): AbilityLookup<Int>? {
    val keyword = sa.keyword ?: sa.trigger?.keyword ?: return null
    if (keyword.static == null) return lookupCopyExceptionKeyword(keyword) ?: lookupResolutionGrantedKeyword(sa, keyword)
    if (keyword.isIntrinsic) return null
    val sourceGrpId = findGrpIdByName(keyword.static.hostCard.name) ?: return AbilityLookup.Missing(AbilityLookupMiss.NoCardData)
    return findGrantedKeywordAbilityGrpId(sourceGrpId, grantedKeywordDefinition(keyword))
        ?.let { AbilityLookup.Resolved(it, AbilityIdentitySource.GrantedKeyword) }
        ?: AbilityLookup.Missing(AbilityLookupMiss.NoRow)
}

/**
 * The row for an activated keyword a resolved effect added, such as equip on an animated artifact. Forge keeps no
 * grantor for it, so the recipient asks for the keyword's own row. Null when no row names it, so other lookups answer.
 */
private fun CardRepository.lookupResolutionGrantedKeyword(
    sa: SpellAbility,
    keyword: KeywordInterface,
): AbilityLookup<Int>? {
    if (keyword.isIntrinsic || !sa.isActivatedAbility) return null
    // The state still has the face's catalog name even if the effect renamed the permanent.
    val recipientGrpId = findGrpIdByName(sa.hostCard.currentState.name) ?: return null
    return findGrantedKeywordAbilityGrpId(recipientGrpId, keyword.original)
        ?.let { AbilityLookup.Resolved(it, AbilityIdentitySource.GrantedKeyword) }
}

/**
 * The copying card's row for a keyword a copy effect added as an exception, such as the crew an Imposter Mech keeps
 * as a copy. The copied card's catalog has no row for it, so the identity is the copying card's only row naming the
 * same keyword. Null when [keyword] is not a copy exception or that card has no single such row, so other lookups
 * still answer.
 */
private fun CardRepository.lookupCopyExceptionKeyword(keyword: KeywordInterface): AbilityLookup<Int>? {
    val host = keyword.hostCard ?: return null
    val copier = copyExceptionSource(host, keyword.original, sameTextOrdinal(host, keyword)) ?: return null
    val name = normalizedKeyword(keyword.keyword.toString())
    return findGrpIdByName(copier.name)
        ?.let(::findByGrpId)
        ?.abilityIds
        ?.map { it.first }
        ?.singleOrNull { name in catalogKeywords(it) }
        ?.let { AbilityLookup.Resolved(it, AbilityIdentitySource.GrantedKeyword) }
}

/**
 * Position of [keyword] among [card]'s current intrinsic keywords with the same text, or null when it is not one of
 * them. A copy state lists the copied card's keywords before the ones its copy effect adds.
 */
private fun sameTextOrdinal(
    card: Card,
    keyword: KeywordInterface,
): Int? =
    card.currentState
        ?.intrinsicKeywords
        .orEmpty()
        .filter { it.original == keyword.original }
        .indexOfFirst { it === keyword }
        .takeIf { it >= 0 }

/**
 * The state whose copy effect added the keyword [keywordText] at [ordinal] among the copy's keywords of that text
 * to [card] as an exception. The latest copy effect on [card] answers when [card] itself hosts it, lists the keyword
 * in `AddKeywords`, and the keyword comes after every copy of that text the copied card carries, such as the second
 * crew 3 on an Imposter Mech copying a Vehicle with crew 3. A keyword at an earlier position, and any keyword a copy
 * effect does not list, came from the card it copied, which answers in turn: its exception is a copiable value.
 * Without an [ordinal], a copied card that carries the keyword answers nothing.
 */
private fun copyExceptionSource(
    card: Card,
    keywordText: String,
    ordinal: Int?,
    visited: MutableSet<Int> = mutableSetOf(),
): CardState? {
    if (!visited.add(card.id)) return null
    val copy = card.cloneStates.maxByOrNull { it.key }?.value ?: return null
    val origin: Card? = copy.origin
    val cause = copy.source ?: return null
    val added =
        cause
            .getParam("AddKeywords")
            ?.removePrefix("IfNew ")
            ?.split(" & ")
            .orEmpty()
    if (keywordText !in added) return origin?.let { copyExceptionSource(it, keywordText, ordinal, visited) }
    if (cause.hostCard?.id != card.id) return null
    val originCount =
        origin
            ?.currentState
            ?.intrinsicKeywords
            .orEmpty()
            .count { it.original == keywordText }
    if (ordinal != null && ordinal < originCount) return origin?.let { copyExceptionSource(it, keywordText, ordinal, visited) }
    return cause.cardState.takeIf { originCount == 0 || ordinal != null }
}

/**
 * The granting static's `AddKeyword` entry behind a live granted keyword.
 * Forge writes the recipient's mana cost or mana value into `CardManaCost` and
 * `ConvertedManaCost` placeholders, so the live text names one recipient while
 * catalog rows are keyed by the definition. Keywords without those placeholders
 * are returned unchanged.
 */
private fun grantedKeywordDefinition(keyword: KeywordInterface): String {
    val recipient = keyword.hostCard ?: return keyword.original
    val definitions = keyword.static.getParam("AddKeyword")?.split(" & ") ?: return keyword.original
    return definitions.firstOrNull { definition ->
        val live =
            when {
                "CardManaCost" in definition -> definition.replace("CardManaCost", recipient.manaCost.shortString)
                "ConvertedManaCost" in definition -> definition.replace("ConvertedManaCost", recipient.cmc.toString())
                else -> return@firstOrNull false
            }
        live == keyword.original
    } ?: keyword.original
}

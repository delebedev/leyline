package leyline.game.data

import leyline.game.codes.SlotKind
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/** Client ability category of an opening-hand action, such as Leyline Axe's. */
const val OPENING_HAND_ABILITY_CATEGORY = 9

/** An additional cost printed on the spell, whether optional or required. */
const val ADDITIONAL_COST_ABILITY_CATEGORY = 5

/**
 * Immutable card metadata from a [CardRepository].
 *
 * Numeric enum values map 1:1 to proto values. Display-name fields preserve values
 * that do not have a corresponding protocol enum.
 */
data class CardData(
    val grpId: Int,
    val titleId: Int,
    val power: String,
    val toughness: String,
    val colors: List<Int>, // proto CardColor values
    val types: List<Int>, // proto CardType values
    val subtypes: List<Int>, // proto SubType values
    val supertypes: List<Int>, // proto SuperType values
    val abilityIds: List<Pair<Int, Int>>, // abilityGrpId:textId pairs
    /**
     * Engine-only ability ids not displayed on the card face. Mirrors the
     * client card-DB `Cards.HiddenAbilityIds` field (same `id:textLocId`
     * shape as [abilityIds]). Hidden rows can describe delayed triggers, granted
     * activations, and abilities of objects such as emblems.
     */
    val hiddenAbilityIds: List<Pair<Int, Int>> = emptyList(),
    /**
     * Per-slot kind aligned 1:1 with [abilityIds]. Sourced from Arena
     * `Abilities.Category` (1=Activated → [SlotKind.Activated]; everything
     * else → [SlotKind.Intrinsic] for triggers/statics). Empty list means
     * "kinds unknown" — consumers should fall back to the legacy
     * "all-after-keywords-are-activated" positional assumption.
     */
    val abilityKinds: List<SlotKind> = emptyList(),
    /** Raw client ability categories aligned with [abilityIds] (2=trigger, 3+=static/passive). */
    val abilityCategories: List<Int> = emptyList(),
    val manaCost: List<Pair<ManaColor, Int>>, // (color, count) from OldSchoolManaText
    val tokenGrpIds: Map<Int, Int> = emptyMap(), // abilityGrpId → tokenGrpId
    /** Client card-DB relationship category for [linkedFaceGrpIds]. */
    val linkedFaceType: Int = 0,
    val linkedFaceGrpIds: List<Int> = emptyList(),
    /** Forge names that have no corresponding fixed GRE enum remain available to non-native heads. */
    val typeNames: List<String> = emptyList(),
    val subtypeNames: List<String> = emptyList(),
    val keywordNames: List<String> = emptyList(),
    /** Definitions supplied by this card's continuous keyword grants. */
    val grantedKeywordAbilityIds: Map<String, Int> = emptyMap(),
    /**
     * Hidden definitions keyed by the Forge variables that a static ability created by this card's effects grants,
     * such as the static of its emblem.
     */
    val effectGrantedAbilityIds: Map<String, Int> = emptyMap(),
    /** Hidden definitions of the triggers, statics and replacements this card gives to cards, keyed by their Forge parameters. */
    val grantedTraitIds: Map<Map<String, String>, Int> = emptyMap(),
    /** Hidden definitions keyed by the Forge variables an emblem-creating effect names. */
    val emblemAbilityIds: Map<String, Int> = emptyMap(),
) {
    val isMultiFace: Boolean get() = linkedFaceGrpIds.isNotEmpty()

    /** Hidden rows no Forge variable names; their order is what identifies them. */
    val positionalHiddenRows: List<Pair<Int, Int>>
        get() =
            hiddenAbilityIds.filterNot {
                it.first in emblemAbilityIds.values || it.first in effectGrantedAbilityIds.values || it.first in grantedTraitIds.values
            }
}

/** The catalog category of a spell's effect row. */
const val SPELL_EFFECT_ABILITY_CATEGORY = 4

/**
 * The face's spell-effect rows; null when the catalog does not list every row's kind. Only an instant or sorcery
 * face has any: a permanent's spell has none. A keyword row the catalog files as a spell effect, such as Ascend's,
 * is not one.
 */
fun CardData.spellEffectRows(): List<Int>? =
    abilityIds
        .takeIf { it.size == abilityCategories.size }
        ?.zip(abilityCategories)
        ?.filter { (row, category) -> isInstantOrSorcery && category == SPELL_EFFECT_ABILITY_CATEGORY && row.first !in SPELL_KEYWORD_ROWS }
        ?.map { (row, _) -> row.first }

/** The face's only spell-effect row; none when the catalog does not list every row's kind or the face has several. */
fun CardData.soleSpellEffectRow(): Int? = spellEffectRows()?.singleOrNull()

/** Names an applied land grant. A spell with several effect rows needs an unambiguous land clause. */
fun CardRepository.additionalLandSpellEffectRow(data: CardData): Int? {
    val rows = data.spellEffectRows().orEmpty()
    return rows.singleOrNull() ?: rows.singleOrNull { row ->
        findAbilityLocalization(row)?.text?.let(EXTRA_LAND_CLAUSE::containsMatchIn) == true
    }
}

/**
 * The rows a face's spell and its targeting clauses take. [sole] is the face's only spell-effect row. A face with
 * several, such as one that also draws a card, names its targets in [targeting], in clause order, and the only row
 * that grants a cast without paying in [freeCast].
 */
data class SpellFaceRows(
    val sole: Int? = null,
    val targeting: List<Int> = emptyList(),
    val freeCast: Int? = null,
) {
    /** The row of the targeting clause at [index]; clauses past the last targeting row share it. */
    fun forTargetClause(index: Int): Int? = targeting.getOrNull(index) ?: targeting.lastOrNull()
}

/** [data]'s spell rows. When no row's text names a target, a targeting clause takes the first row. */
fun CardRepository.spellFaceRows(data: CardData): SpellFaceRows {
    val rows = data.spellEffectRows().orEmpty()

    fun matching(text: Regex) = rows.filter { row -> findAbilityLocalization(row)?.text?.let(text::containsMatchIn) == true }
    return SpellFaceRows(rows.singleOrNull(), matching(TARGET_WORD).ifEmpty { rows.take(1) }, matching(FREE_CAST).singleOrNull())
}

private val TARGET_WORD = Regex("\\btargets?\\b", RegexOption.IGNORE_CASE)
private val FREE_CAST = Regex("\\bmay cast\\b.*\\bwithout paying\\b", RegexOption.IGNORE_CASE)
private val EXTRA_LAND_CLAUSE = Regex("""\bplay an additional land this turn\b""", RegexOption.IGNORE_CASE)

/** The face is an instant or a sorcery, the only kind of face whose spell has a spell-effect row. */
val CardData.isInstantOrSorcery: Boolean get() = types.any { it in INSTANT_OR_SORCERY }

private val INSTANT_OR_SORCERY = setOf(CardType.Instant.number, CardType.Sorcery.number)

/** Catalog rows of spell keywords filed under the spell-effect category: Cipher, Ascend, Awaken and Paradigm. */
private val SPELL_KEYWORD_ROWS = setOf(100, 165, 359, 405)

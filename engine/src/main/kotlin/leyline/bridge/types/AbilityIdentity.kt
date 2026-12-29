package leyline.bridge.types

sealed interface AbilityDefinitionRef {
    val definitionId: Int

    data class SpellAbility(
        override val definitionId: Int,
    ) : AbilityDefinitionRef

    data class Trigger(
        override val definitionId: Int,
    ) : AbilityDefinitionRef

    data class StaticAbility(
        override val definitionId: Int,
    ) : AbilityDefinitionRef
}

enum class AbilityKeywordFamily {
    Backup,
    Mentor,
}

data class ResolvedAbilityIdentity(
    val definition: AbilityDefinitionRef,
    val abilityGrpId: Int,
    val keywordFamily: AbilityKeywordFamily? = null,
)

/**
 * Outcome of one ability identity lookup: the value and the source that answered it, or the reason none did.
 *
 * [T] is what the lookup site produces: a [ResolvedAbilityIdentity] for definition lookups, a catalog row
 * for stack entries and cast offers, or a row with its occurrence for activated offers.
 */
sealed interface AbilityLookup<out T> {
    data class Resolved<out T>(
        val value: T,
        val via: AbilityIdentitySource,
    ) : AbilityLookup<T>

    data class Missing(
        val reason: AbilityLookupMiss,
    ) : AbilityLookup<Nothing>

    fun valueOrNull(): T? = (this as? Resolved<T>)?.value
}

/** The source that answered an identity lookup. */
enum class AbilityIdentitySource(
    val label: String,
) {
    /** The definition's row in the source card's registry. */
    Registry("registry"),

    /**
     * A continuous `AddAbility` grant matched to its granting static's hidden row. For a trigger, also one that a
     * resolved effect gave or that belongs to another card.
     */
    ContinuousGrant("continuous-grant"),

    /** An ability a resolved effect added, matched to the donor's hidden row. */
    ResolutionGrant("resolution-grant"),

    /** A keyword granted by a static or a copy effect's exception, matched to the granting card's catalog row. */
    GrantedKeyword("granted-keyword"),

    /** An ability a copy took from the card it copied, matched to that card's catalog row. */
    CopiedCard("copied-card"),

    /** An inherent ability of a player designation. */
    PlayerDesignation("player-designation"),

    /** The cleanup row recorded for a pending trigger. */
    PendingTriggerCleanup("pending-trigger-cleanup"),

    /** The row recorded when the trigger was first seen pending. */
    PendingTrigger("pending-trigger"),

    /** The row of the ability that created a delayed trigger. */
    SpawningAbility("spawning-ability"),

    /** The only triggered row on the card that created a delayed trigger. */
    SpawningSoleTrigger("spawning-sole-trigger"),

    /** The mode chosen for the ability's invocation. */
    ModalChoice("modal-choice"),

    /** The identity recorded for a stack entry when it was put on the stack. */
    StackRecorded("stack-recorded"),

    /** A Saga chapter row. */
    SagaChapter("saga-chapter"),

    /** The fixed Paradigm delayed-trigger row. */
    ParadigmDelayed("paradigm-delayed"),

    /** A fixed keyword row for a stack entry (Decayed, Cascade, Training). */
    KeywordRow("keyword-row"),

    /** The source card's first triggered row for Discover. */
    DiscoverTrigger("discover-trigger"),

    /** A cast rail's fixed or keyword-base row. */
    RailFixed("rail-fixed"),

    /** A cast rail's per-card alternative cost row. */
    RailCatalog("rail-catalog"),

    /** The recipient's ordinal for a granted activated ability. */
    GrantOrdinal("grant-ordinal"),

    /** The printed keyword slot of the ability. */
    KeywordSlot("keyword-slot"),

    /** The first printed slot carrying the resolved row. */
    PrintedSlot("printed-slot"),

    /**
     * A card's own spell, matched to its face's only spell-effect row or, on a face with several, to the row
     * its targeting clause or its free-cast effect takes.
     */
    SpellEffectRow("spell-effect-row"),

    /** An Aura spell, matched to its Enchant keyword's row. */
    EnchantRow("enchant-row"),

    /** The card of a spell on the stack: a spell is identified by its card, not by an ability row. */
    SpellCard("spell-card"),
}

/**
 * Why an identity lookup found no row. An [expected] reason names an absence the catalog has by design; the
 * ledger counts it apart from real misses.
 */
enum class AbilityLookupMiss(
    val label: String,
    val expected: Boolean = false,
) {
    /** The source card has no catalog data. */
    NoCardData("no-card-data"),

    /** The definition has no row in the registry. */
    NoRow("no-row"),

    /** A stack entry fell back to its source card's row. */
    SourceCardRow("source-card-row"),

    /** The resolved row has no printed slot or grant ordinal. */
    NoOccurrence("no-occurrence"),

    /** An alternative cast has no cast rail, so its offer falls back to the ability's own keyword row. */
    NoRail("no-rail"),

    /** A spell whose card has no spell-effect row, such as a creature spell: the card itself identifies it. */
    NoSpellEffectRow("no-spell-effect-row", expected = true),

    /** A mana ability a land has from its basic land type, without a printed slot of its own. */
    TypeDerivedMana("type-derived-mana", expected = true),
}

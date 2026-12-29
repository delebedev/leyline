package leyline.game.state

import forge.card.GamePieceType
import forge.game.CardTraitBase
import forge.game.ability.AbilityFactory
import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardState
import forge.game.card.CardTraitChanges
import forge.game.keyword.Keyword
import forge.game.keyword.KeywordInterface
import forge.game.replacement.ReplacementEffect
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbility
import forge.game.trigger.Trigger
import leyline.bridge.interaction.SpellAbilityShapes
import leyline.bridge.interaction.TargetGroupShapes
import leyline.bridge.types.AbilityDefinitionRef
import leyline.bridge.types.AbilityIdentitySource
import leyline.bridge.types.AbilityKeywordFamily
import leyline.bridge.types.AbilityLookup
import leyline.bridge.types.AbilityLookupMiss
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.ResolvedAbilityIdentity
import leyline.bridge.types.copyChain
import leyline.game.codes.SlotEntry
import leyline.game.codes.SlotKind
import leyline.game.codes.SlotLayout
import leyline.game.data.BasicLandAbilities
import leyline.game.data.CardData
import leyline.game.data.KeywordAbilityIds
import leyline.game.data.RingCatalog
import leyline.game.data.STATIC_ABILITY_CATEGORY
import leyline.game.data.SpellFaceRows
import leyline.game.data.TRIGGER_ABILITY_CATEGORY
import leyline.game.data.forgeParams
import leyline.game.data.grantedTraitText
import leyline.game.data.grantedTraitVariables
import leyline.game.data.resolutionGrantedAbilityVariables
import leyline.game.data.soleSpellEffectRow
import leyline.game.data.spellEffectRows
import leyline.game.snapshot.EmblemSnapshot

/**
 * Maps stable Forge definition IDs (SpellAbility, Trigger, StaticAbility) to client
 * abilityGrpId slots for a single card.
 *
 * Slot ordering follows [CardData.abilityIds] verbatim — the same shape
 * the client's `Cards.AbilityIds` column produces. Mana abilities and
 * unslotted intrinsic traits fall back to slot 0.
 */
@Suppress("LongParameterList")
class AbilityRegistry private constructor(
    private val saMap: Map<Int, Int>,
    private val staticMap: Map<Int, Int>,
    private val triggerMap: Map<Int, Int>,
    private val keywordFamilies: Map<AbilityDefinitionRef, AbilityKeywordFamily>,
    private val hiddenGrantRows: List<Pair<Int, Int>> = emptyList(),
    val sourceCardGrpId: Int,
    val slotLayout: SlotLayout = SlotLayout.Companion.EMPTY,
    private val grantedKeywordAbilityGrpId: (SpellAbility) -> Int? = { null },
    private val keywordSlotIndices: Map<Int, Int> = emptyMap(),
    private val grantedIds: GrantedAbilityIds = GrantedAbilityIds(),
    private val builtSpellAbilityDefinitions: Set<Int> = emptySet(),
    private val ledger: AbilityIdentityLedger? = null,
    private val spellRows: SpellFaceRows = SpellFaceRows(),
    private val otherFaceSpellRows: Map<String, SpellFaceRows> = emptyMap(),
    private val enchantRow: Int? = null,
    private val effectGrantedAbilityIds: Map<String, Int> = emptyMap(),
    private val grantedTraitIds: Map<Map<String, String>, Int> = emptyMap(),
) {
    /**
     * True while the definitions this registry was built from still match the live card.
     *
     * Forge regenerates a card's [SpellAbility] instances on zone changes, so cached
     * definition-id rows go stale even though the printed slots are unchanged.
     * The Ring earns triggered definitions independently of its spell-ability list.
     */
    fun matchesLiveDefinitions(card: Card): Boolean {
        val live = card.spellAbilities
        val spellsMatch = live.size == builtSpellAbilityDefinitions.size && live.all { it.definitionId in builtSpellAbilityDefinitions }
        return spellsMatch && (!RingCatalog.isRing(card) || ringTriggersMatch(card))
    }

    private fun ringTriggersMatch(card: Card): Boolean =
        card.triggers.size == triggerMap.size &&
            card.triggers.all { triggerMap[it.definitionId] == RingCatalog.triggerGrpId(it) }

    /** Resolve a live or copied SpellAbility through its stable definition identity. */
    fun forSpellAbility(ability: SpellAbility): Int? = lookupRow(ability).valueOrNull()

    /** The row of a live or copied SpellAbility, and which source on this card answered. */
    private fun lookupRow(ability: SpellAbility): AbilityLookup<Int> {
        if (ability.originalAbility != null) return lookupRow(ability.originalAbility)
        if (ability.grantorStatic != null) {
            return grantedAbilityGrpId(ability)?.let { AbilityLookup.Resolved(it, AbilityIdentitySource.ContinuousGrant) }
                ?: AbilityLookup.Missing(AbilityLookupMiss.NoRow)
        }
        grantedKeywordAbilityGrpId(ability)?.let { return AbilityLookup.Resolved(it, AbilityIdentitySource.GrantedKeyword) }
        forSpellAbility(ability.definitionId)?.let { return AbilityLookup.Resolved(it, AbilityIdentitySource.Registry) }
        // The card's own spell, under whichever definition id Forge gave it in its current or an earlier zone.
        // A spell of another face, such as an Adventure or a split half, takes that face's row.
        // A sub-ability of the spell, such as the damage of an Adventure, takes the spell's row, and so does
        // the spell cast through a keyword such as Flashback.
        // An Aura spell targets what its Enchant keyword names, and takes that keyword's row. A Bestow cast has its
        // own row above.
        val spell = ability.rootAbility.takeIf { it.isSpell } ?: return AbilityLookup.Missing(AbilityLookupMiss.NoRow)
        val rows = spell.cardState?.name?.let(otherFaceSpellRows::get) ?: spellRows
        val row =
            rows.sole ?: when {
                ability.usesTargeting() -> rows.forTargetClause(TargetGroupShapes.groupIndex(ability) - 1)
                SpellAbilityShapes.grantsFreeCast(ability) -> rows.freeCast
                else -> null
            }
        return row?.let { AbilityLookup.Resolved(it, AbilityIdentitySource.SpellEffectRow) }
            ?: enchantRow?.let { AbilityLookup.Resolved(it, AbilityIdentitySource.EnchantRow) }
            ?: AbilityLookup.Missing(AbilityLookupMiss.NoRow)
    }

    /** SpellAbility definition ID → abilityGrpId (mana + activated). */
    fun forSpellAbility(definitionId: Int): Int? = resolve(AbilityDefinitionRef.SpellAbility(definitionId))?.abilityGrpId

    /** StaticAbility definition ID → abilityGrpId. */
    fun forStaticAbility(definitionId: Int): Int? = resolve(AbilityDefinitionRef.StaticAbility(definitionId))?.abilityGrpId

    /** Trigger definition ID → abilityGrpId. */
    fun forTrigger(definitionId: Int): Int? = resolve(AbilityDefinitionRef.Trigger(definitionId))?.abilityGrpId

    fun resolve(definition: AbilityDefinitionRef): ResolvedAbilityIdentity? {
        val abilityGrpId =
            when (definition) {
                is AbilityDefinitionRef.SpellAbility -> saMap[definition.definitionId]
                is AbilityDefinitionRef.Trigger -> triggerMap[definition.definitionId]
                is AbilityDefinitionRef.StaticAbility -> staticMap[definition.definitionId]
            } ?: return null
        return ResolvedAbilityIdentity(definition, abilityGrpId, keywordFamilies[definition])
    }

    /** Resolve an ability added by a continuous `AddAbility` effect. */
    fun grantedAbilityGrpId(ability: SpellAbility): Int? {
        val grantor = ability.grantorStatic ?: return null
        effectGrantedAbilityGrpId(grantor, ability)?.let { return it }
        // An effect's static is not printed on this card, so the position of a printed grant cannot name it.
        if (grantor.hostCard.gamePieceType == GamePieceType.EFFECT) return null
        if (hiddenGrantRows.size == 1) return hiddenGrantRows.single().first
        val variables =
            grantor.hostCard.staticAbilities
                .orEmpty()
                .flatMap { it.getParam("AddAbility")?.split(" & ").orEmpty() }
                .distinct()
        // Continuous rows lead the hidden layout; resolution-grant rows may follow them.
        val resolutionRows =
            grantor.cardState
                ?.let(::resolutionGrantVariables)
                .orEmpty()
                .count { it !in variables }
        if (variables.size != hiddenGrantRows.size && variables.size + resolutionRows != hiddenGrantRows.size) return null
        val matching =
            variables.withIndex().filter { (_, variable) ->
                val script = AbilityUtils.getSVar(grantor, variable)
                script.isNotEmpty() && AbilityFactory.getMapParams(script) == ability.originalMapParams
            }
        return matching.singleOrNull()?.let { hiddenGrantRows[it.index].first }
    }

    /** The row of an ability granted by a static that an effect of this card created, by the variable that names it. */
    private fun effectGrantedAbilityGrpId(
        grantor: StaticAbility,
        ability: SpellAbility,
    ): Int? =
        grantor
            .getParam("AddAbility")
            ?.split(" & ")
            .orEmpty()
            .filter { it in effectGrantedAbilityIds }
            .singleOrNull { AbilityFactory.getMapParams(AbilityUtils.getSVar(grantor, it)) == ability.originalMapParams }
            ?.let(effectGrantedAbilityIds::getValue)

    /**
     * Resolve an ability that an Animate or AnimateAll effect defined on this card added when it resolved.
     *
     * Hidden rows list continuous `AddAbility` grants first, then resolution grants in variable-name order.
     * A layout that does not match that shape resolves nothing rather than guessing a row.
     */
    private fun resolutionGrantedAbilityGrpId(ability: SpellAbility): Int? {
        val state = resolutionGrantState(ability) ?: return null
        val svars = state.sVars
        val staticVariables =
            state.staticAbilities
                .flatMap { it.getParam("AddAbility")?.split(" & ").orEmpty() }
                .distinct()
        val resolutionVariables = resolutionGrantVariables(state)
        val variables = (staticVariables + resolutionVariables).distinct()
        if (variables.size != hiddenGrantRows.size) return null
        val variable =
            resolutionVariables.singleOrNull { AbilityFactory.getMapParams(svars.getValue(it)) == ability.originalMapParams }
                ?: return null
        return hiddenGrantRows[variables.indexOf(variable)].first
    }

    /** The row of one of this card's own abilities, which a grant copied to another card. */
    private fun copiedTraitGrpId(trait: CardTraitBase): Int? =
        when (trait) {
            is Trigger -> forTrigger(trait.definitionId)
            is StaticAbility -> forStaticAbility(trait.definitionId)
            else -> null
        }?.takeIf { it > 0 }

    /** One ability an effect currently gives a card, with the trait timestamp and static id that own its lifetime. */
    private class TraitGrant(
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

    companion object {
        private const val INITIAL_UNIQUE_ABILITY_ID = 50

        /** Copied abilities use the original definition's catalog, rather than the copying effect's catalog. */
        internal fun identitySource(ability: SpellAbility): Card =
            ability.originalAbility?.let(::identitySource) ?: ability.grantorStatic?.hostCard?.let(::catalogHost) ?: ability.hostCard

        /** The card a grant made by [host] is named after: the card that made a plain effect, otherwise [host], an emblem included. */
        private fun catalogHost(host: Card): Card =
            host.takeIf { it.isEmblem || it.gamePieceType != GamePieceType.EFFECT } ?: host.effectSource ?: host

        /** Resolve the original definition's catalog without retaining a live ability. */
        fun resolveSpellAbility(
            ability: SpellAbility,
            cardDataLookup: (Card) -> CardData?,
            registryLookup: (Card, CardData?) -> AbilityRegistry?,
        ): ResolvedAbilityIdentity? = lookupSpellAbility(ability, cardDataLookup, registryLookup).valueOrNull()

        /**
         * Look up the original definition's identity and record the outcome in the answering registry's ledger.
         * A source without catalog data has no registry and so no ledger; that miss is returned but not counted.
         */
        fun lookupSpellAbility(
            ability: SpellAbility,
            cardDataLookup: (Card) -> CardData?,
            registryLookup: (Card, CardData?) -> AbilityRegistry?,
        ): AbilityLookup<ResolvedAbilityIdentity> {
            val original = generateSequence(ability) { it.originalAbility }.last()
            val definition = AbilityDefinitionRef.SpellAbility(original.definitionId)
            resolutionGrantState(original)?.card?.let { donor ->
                val donorRegistry = registryLookup(donor, cardDataLookup(donor))
                donorRegistry?.resolutionGrantedAbilityGrpId(original)?.let {
                    return donorRegistry.recordSpellAbility(
                        AbilityLookup.Resolved(ResolvedAbilityIdentity(definition, it), AbilityIdentitySource.ResolutionGrant),
                    )
                }
            }
            val source = identitySource(ability)
            val sourceData = cardDataLookup(source)
            val registry = registryLookup(source, sourceData) ?: return AbilityLookup.Missing(AbilityLookupMiss.NoCardData)
            val row =
                when (val lookup = registry.lookupRow(ability)) {
                    is AbilityLookup.Missing -> {
                        copiedCardRow(lookup, source, definition, cardDataLookup, registryLookup)?.let { (copied, found) ->
                            return copied.recordSpellAbility(found)
                        }
                        // A spell whose card has no spell-effect row is identified by the card itself.
                        val expected = lookup.reason == AbilityLookupMiss.NoRow && original.isSpell && hasNoSpellEffectRow(sourceData)
                        return registry.recordSpellAbility(
                            if (expected) AbilityLookup.Missing(AbilityLookupMiss.NoSpellEffectRow) else lookup,
                        )
                    }
                    is AbilityLookup.Resolved -> lookup
                }
            val identity =
                registry.resolve(definition)?.takeIf { it.abilityGrpId == row.value }
                    ?: ResolvedAbilityIdentity(definition, row.value)
            registry.ledger?.checkRow(AbilityIdentityLedger.Site.SpellAbility, ability, row.value, row.via)
            return registry.recordSpellAbility(AbilityLookup.Resolved(identity, row.via))
        }

        private fun AbilityRegistry.recordSpellAbility(
            lookup: AbilityLookup<ResolvedAbilityIdentity>,
        ): AbilityLookup<ResolvedAbilityIdentity> = ledger?.record(AbilityIdentityLedger.Site.SpellAbility, lookup) ?: lookup

        /** Immutable identity observed while the caller owns the live Forge graph. */
        data class ActivatedIdentity(
            val definition: AbilityDefinitionRef.SpellAbility,
            val abilityGrpId: Int,
            val uniqueAbilityId: Int?,
            val grant: EffectProjectionFacts.GrantedAbilityEntry?,
        ) {
            /** The occurrence a mana offer can name. An ability granted by a resolved effect has no row on the object. */
            val listedUniqueAbilityId: Int?
                get() = uniqueAbilityId?.takeIf { grant != null || it < GrantedAbilityIds.FIRST_GRANTED_ID }
        }

        /** Resolve definition, catalog row, recipient ordinal, and current grant lifetime together. */
        fun resolveActivated(
            card: Card,
            ability: SpellAbility,
            cardDataLookup: (Card) -> CardData?,
            registryLookup: (Card, CardData?) -> AbilityRegistry?,
            fallbackAbilityGrpId: Int = 0,
            missingRowLedger: AbilityIdentityLedger? = null,
        ): ActivatedIdentity {
            val resolved = resolveSpellAbility(ability, cardDataLookup, registryLookup)
            val abilityGrpId = resolved?.abilityGrpId ?: fallbackAbilityGrpId
            val cardData = cardDataLookup(card)
            val grants = traitGrants(card)
            val grantIndex =
                grants.indexOfFirst { (it.trait as? SpellAbility)?.id == ability.id }.takeIf { it >= 0 }
                    ?: grants
                        .withIndex()
                        .singleOrNull { (_, grant) ->
                            val granted = grant.trait as? SpellAbility
                            granted?.definitionId == ability.definitionId && granted.grantorStatic == ability.grantorStatic
                        }?.index
            val recipientRegistry = registryLookup(card, cardData)
            val grantKeys = grants.map { it.key }
            recipientRegistry?.grantedIds?.retain(grantKeys.toSet())
            val original = generateSequence(ability) { it.originalAbility }.last()
            if (abilityGrpId == 0) missingRowLedger?.recordMissingActivationRow(ForgeCardId(card.id), original.definitionId, card.name)
            val occurrence =
                if (abilityGrpId != 0 && cardData != null && grantIndex != null) {
                    recipientRegistry?.grantedIds?.idFor(grantKeys[grantIndex])?.let {
                        AbilityLookup.Resolved(it, AbilityIdentitySource.GrantOrdinal)
                    }
                } else {
                    recipientRegistry
                        ?.takeIf { abilityGrpId != 0 }
                        ?.keywordSlotIndices
                        ?.get(original.definitionId)
                        ?.takeIf { cardData?.abilityIds?.getOrNull(it)?.first == abilityGrpId }
                        ?.let { AbilityLookup.Resolved(INITIAL_UNIQUE_ABILITY_ID + it, AbilityIdentitySource.KeywordSlot) }
                        ?: cardData?.let { occurrenceFor(it, abilityGrpId) }
                } ?: AbilityLookup.Missing(
                    when {
                        abilityGrpId == 0 -> AbilityLookupMiss.NoRow
                        BasicLandAbilities.byTypeDerivedManaAbility(card, original) == abilityGrpId -> AbilityLookupMiss.TypeDerivedMana
                        else -> AbilityLookupMiss.NoOccurrence
                    },
                )
            recipientRegistry?.ledger?.record(AbilityIdentityLedger.Site.Activated, occurrence)
            val uniqueAbilityId = occurrence.valueOrNull()
            val grant =
                grantIndex?.let { index ->
                    val grantor = ability.grantorStatic?.hostCard
                    if (cardData == null || uniqueAbilityId == null || grantor == null) {
                        null
                    } else {
                        EffectProjectionFacts.GrantedAbilityEntry(
                            ForgeCardId(card.id),
                            grants[index].timestamp,
                            grants[index].staticId,
                            abilityGrpId,
                            uniqueAbilityId,
                            // The client is never sent a plain effect, so its grant names the card that made it.
                            ForgeCardId(catalogHost(grantor).id),
                            ability.originalAbility?.let { ForgeCardId(identitySource(it).id) },
                        )
                    }
                }
            return ActivatedIdentity(AbilityDefinitionRef.SpellAbility(original.definitionId), abilityGrpId, uniqueAbilityId, grant)
        }

        /** Current grant facts; effect allocation and retirement remain with EffectTracker. */
        fun grantedAbilityEntries(
            card: Card,
            cardDataLookup: (Card) -> CardData?,
            registryLookup: (Card, CardData?) -> AbilityRegistry?,
        ): List<EffectProjectionFacts.GrantedAbilityEntry> {
            val grants = traitGrants(card)
            val recipientIds = registryLookup(card, cardDataLookup(card))?.grantedIds
            recipientIds?.retain(grants.mapTo(mutableSetOf()) { it.key })
            if (grants.isEmpty()) return emptyList()
            val (activated, others) = grants.partition { it.trait is SpellAbility }
            return activated.mapNotNull { resolveActivated(card, it.trait as SpellAbility, cardDataLookup, registryLookup).grant } +
                others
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
                                ForgeCardId(source.id),
                                original?.let { ForgeCardId(it.id) },
                            )
                    }
                    // Forge builds some abilities, such as Ward or one that triggers on two events, as several triggers.
                    .distinctBy { (_, entry) -> entry }
                    .mapNotNull { (grant, entry) -> recipientIds?.let { entry.copy(uniqueAbilityId = it.idFor(grant.key)) } }
        }

        /**
         * The trigger [card] gives to cards and its hidden row, for a catalog that does not say which ability each
         * hidden row describes. A hidden trigger row can also describe a delayed trigger, so only a card with one row
         * and one such trigger is unambiguous.
         */
        private fun soleGrantedTrigger(
            card: Card,
            cardData: CardData,
            rowCategory: (Int) -> Int?,
        ): Map<Map<String, String>, Int> {
            val row = cardData.hiddenAbilityIds.singleOrNull { rowCategory(it.first) == TRIGGER_CATEGORY }?.first ?: return emptyMap()
            val state = card.currentState
            val scripts = state.sVars
            val definitions =
                (state.intrinsicSpellAbilities + state.staticAbilities).map { it.originalMapParams } + scripts.values.map(::forgeParams)
            return definitions
                .flatMap { grantedTraitVariables(it).entries }
                .filter { it.value == TRIGGER_CATEGORY }
                .mapNotNullTo(mutableSetOf()) { scripts[it.key]?.let(::forgeParams) }
                .singleOrNull { grantedTraitText(it) != null }
                ?.let { mapOf(it to row) }
                .orEmpty()
        }

        private data class GrantedTrait(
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
        private fun resolveGrantedTrait(
            card: Card,
            trait: CardTraitBase,
            cardDataLookup: (Card) -> CardData?,
            registryLookup: (Card, CardData?) -> AbilityRegistry?,
        ): GrantedTrait? {
            val definer = trait.cardState?.card?.let(::catalogHost) ?: return null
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

        /** Triggers an effect gave [card]. One copied from another card counts as intrinsic but is not in the recipient's catalog. */
        private fun grantedTriggerDefinitions(card: Card): Set<Int> =
            card.changedCardTraits.values().flatMapTo(mutableSetOf()) { changes ->
                (changes as? CardTraitChanges)?.getTriggers().orEmpty().map { it.definitionId }
            }

        /** Abilities added to [card] by a continuous effect or by a resolved Animate effect. */
        private fun traitGrants(card: Card): List<TraitGrant> =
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
        private fun resolutionGrantState(ability: SpellAbility): CardState? =
            ability.cardState?.takeIf {
                !ability.isIntrinsic && ability.originalAbility == null && ability.grantorStatic == null && ability.keyword == null
            }

        /** Resolution-granted ability variables defined on [state], in the name order the catalog publishes them. */
        private fun resolutionGrantVariables(state: CardState): List<String> {
            val svars = state.sVars
            return (state.intrinsicSpellAbilities.map { it.originalMapParams } + svars.values.map(AbilityFactory::getMapParams))
                .flatMap(::resolutionGrantedAbilityVariables)
                .filter { it in svars }
                .distinct()
                .sorted()
        }

        internal fun uniqueAbilityIdFor(
            cardData: CardData,
            abilityGrpId: Int,
        ): Int? = occurrenceFor(cardData, abilityGrpId)?.value

        private fun occurrenceFor(
            cardData: CardData,
            abilityGrpId: Int,
        ): AbilityLookup.Resolved<Int>? {
            if (abilityGrpId == 0) return null
            val index = cardData.abilityIds.indexOfFirst { it.first == abilityGrpId }
            // A type-derived mana definition need not occupy a printed slot on this land.
            if (index < 0) return null
            return AbilityLookup.Resolved(INITIAL_UNIQUE_ABILITY_ID + index, AbilityIdentitySource.PrintedSlot)
        }

        /** Empty registry — no mappings. */
        val EMPTY =
            AbilityRegistry(emptyMap(), emptyMap(), emptyMap(), emptyMap(), sourceCardGrpId = 0, slotLayout = SlotLayout.Companion.EMPTY)

        /**
         * Build a registry from a live Forge [card] and its [cardData].
         * Uses [cardData.abilityIds] verbatim as the slot layout.
         */
        fun build(
            card: Card,
            cardData: CardData,
            grantedKeywordAbilityGrpId: (SpellAbility) -> Int? = { null },
            grantedIds: GrantedAbilityIds = GrantedAbilityIds(),
            ledger: AbilityIdentityLedger? = null,
            rowCategory: (Int) -> Int? = { null },
            rowKeywords: (Int) -> Set<String> = { emptySet() },
            rowBaseId: (Int) -> Int = { 0 },
            spellRows: SpellFaceRows = SpellFaceRows(cardData.soleSpellEffectRow()),
            otherFaceSpellRows: Map<String, SpellFaceRows> = emptyMap(),
        ): AbilityRegistry {
            val abilityIds = cardData.abilityIds
            val grantedTraitIds = cardData.grantedTraitIds.ifEmpty { soleGrantedTrigger(card, cardData, rowCategory) }
            val builtSpellAbilityDefinitions = card.spellAbilities.mapTo(mutableSetOf()) { it.definitionId }
            val grantedKeywordIds =
                card.spellAbilities
                    .mapNotNull { ability ->
                        grantedKeywordAbilityGrpId(ability)?.let { ability.definitionId to it }
                    }.toMap()
            // Rooms match rows by position, so with a row missing none of them can be named.
            val roomsUnmatched = card.type.isDungeon && card.triggers.size != abilityIds.size
            if (abilityIds.isEmpty() || roomsUnmatched) {
                return AbilityRegistry(
                    grantedKeywordIds,
                    emptyMap(),
                    emptyMap(),
                    emptyMap(),
                    sourceCardGrpId = cardData.grpId,
                    grantedKeywordAbilityGrpId = grantedKeywordAbilityGrpId,
                    grantedIds = grantedIds,
                    builtSpellAbilityDefinitions = builtSpellAbilityDefinitions,
                    ledger = ledger,
                    effectGrantedAbilityIds = cardData.effectGrantedAbilityIds,
                    grantedTraitIds = grantedTraitIds,
                )
            }

            val fallbackGrpId = abilityIds[0].first
            val saMap = mutableMapOf<Int, Int>()
            val staticMap = mutableMapOf<Int, Int>()
            val triggerMap = mutableMapOf<Int, Int>()
            val keywordFamilies = mutableMapOf<AbilityDefinitionRef, AbilityKeywordFamily>()
            val keywordSlotIndices = mutableMapOf<Int, Int>()

            val keywordRows =
                if (card.type.isDungeon) {
                    card.triggers.zip(abilityIds).forEach { (trigger, row) -> triggerMap[trigger.definitionId] = row.first }
                    KeywordRows(0, emptySet())
                } else {
                    mapKeywords(card, cardData, rowKeywords, saMap, staticMap, triggerMap, keywordFamilies, keywordSlotIndices)
                }
            val chapterRows = TriggerRows.chapters(card.triggers.orEmpty(), cardData, rowBaseId)
            triggerMap.putAll(chapterRows)
            repeat(keywordRows.unbound.size) {
                ledger?.record(AbilityIdentityLedger.Site.KeywordSlot, AbilityLookup.Missing(AbilityLookupMiss.NoRow))
            }
            val keywordCount = keywordRows.declarations
            val slotKinds =
                abilityIds.mapIndexed { i, _ ->
                    when {
                        cardData.abilityKinds.size == abilityIds.size -> cardData.abilityKinds[i]
                        i in keywordRows.slots -> SlotKind.Keyword
                        else -> SlotKind.Activated
                    }
                }
            // A named keyword can occupy an activated row anywhere in the catalog.
            val activatedSlotIndices =
                abilityIds.indices.filter { slotKinds[it] == SlotKind.Activated && it !in keywordRows.slots }
            val manaSlotIndices =
                if (cardData.abilityKinds.size == abilityIds.size) {
                    abilityIds.indices.filter {
                        slotKinds[it] == SlotKind.Mana
                    }
                } else {
                    emptyList()
                }
            mapActivatedAbilities(card, abilityIds, activatedSlotIndices, saMap)
            mapReconfigureUnattachAbilities(card, saMap)
            mapStationThresholdStatics(card, abilityIds, staticMap)
            mapManaAbilities(card, abilityIds, manaSlotIndices, fallbackGrpId, saMap)
            mapUnclaimedIntrinsicTriggers(card, cardData, abilityIds, keywordRows, chapterRows.values.toSet(), triggerMap)
            mapUnclaimedIntrinsicStatics(card, cardData, abilityIds, keywordRows, staticMap)
            mapUnclaimedLegacyStatics(card, cardData, abilityIds, keywordRows, staticMap)
            // A trigger no layout claimed takes no activated row: it is left unmapped rather than shown as that ability.
            val triggerFallbackGrpId = fallbackGrpId.takeIf { cardData.abilityCategories.firstOrNull() != ACTIVATED_CATEGORY }
            mapUnclaimedIntrinsics(card, fallbackGrpId, triggerFallbackGrpId, staticMap, triggerMap)
            for (trigger in card.triggers.orEmpty()) {
                EmblemSnapshot.rulesEmblemTriggerGrpId(card, trigger)?.let { triggerMap[trigger.definitionId] = it }
            }
            saMap.putAll(grantedKeywordIds)

            // Derive SlotLayout from the same data — single source of truth.
            // Use cardData.abilityKinds when available so triggers/statics interleaved
            // among Arena's slots (e.g. Kaito at slot 0) get classified correctly.
            val virtualSlots = reconfigureUnattachSlot(card)
            val activatedCount = slotKinds.count { it == SlotKind.Activated } + virtualSlots.count { it.kind == SlotKind.Activated }
            val slots =
                abilityIds.mapIndexed { i, (grpId, textId) ->
                    SlotEntry(grpId, textId, slotKinds[i])
                } + virtualSlots
            val layout = SlotLayout(keywordCount, activatedCount, slots)

            return AbilityRegistry(
                saMap,
                staticMap,
                triggerMap,
                keywordFamilies,
                cardData.positionalHiddenRows,
                cardData.grpId,
                layout,
                grantedKeywordAbilityGrpId,
                keywordSlotIndices,
                grantedIds,
                builtSpellAbilityDefinitions,
                ledger,
                spellRows,
                otherFaceSpellRows,
                keywordRows.enchantRow?.takeIf { card.isAura },
                cardData.effectGrantedAbilityIds,
                grantedTraitIds,
            )
        }

        /**
         * Station threshold rows are per-card static ability ids (e.g. 60002,
         * 60024) interleaved with granted core ability rows. Forge exposes the
         * threshold striations as static abilities whose descriptions start with
         * `STATION N+`; Arena's per-threshold rows are the matching high synthetic
         * ids in card slot order.
         */
        private fun mapStationThresholdStatics(
            card: Card,
            abilityIds: List<Pair<Int, Int>>,
            staticMap: MutableMap<Int, Int>,
        ) {
            val stationStatics =
                card.staticAbilities
                    ?.filter { it.getParam("Description")?.startsWith("STATION ") == true }
                    .orEmpty()
            if (stationStatics.isEmpty()) return

            val thresholdRows = abilityIds.map { it.first }.filter { it >= STATION_THRESHOLD_ABILITY_ID_FLOOR }
            for ((staticAbility, grpId) in stationStatics.zip(thresholdRows)) {
                staticMap[staticAbility.definitionId] = grpId
            }
        }

        /**
         * Phase 1: map each declared intrinsic keyword to the catalog row that names the same keyword, in
         * declaration order among equal keywords. A keyword the catalog names no row for takes its declaration's
         * position, when that row names no keyword. Returns the declaration count.
         */
        @Suppress("LongParameterList")
        private fun mapKeywords(
            card: Card,
            cardData: CardData,
            rowKeywords: (Int) -> Set<String>,
            saMap: MutableMap<Int, Int>,
            staticMap: MutableMap<Int, Int>,
            triggerMap: MutableMap<Int, Int>,
            keywordFamilies: MutableMap<AbilityDefinitionRef, AbilityKeywordFamily>,
            keywordSlotIndices: MutableMap<Int, Int>,
        ): KeywordRows {
            val declarationCards =
                listOfNotNull(
                    card,
                    card.copiedPermanent,
                    card.copyChain().firstOrNull(),
                )
            val declaredFace =
                declarationCards
                    .asSequence()
                    .mapNotNull { it.rules }
                    .flatMap { it.allFaces.asSequence() }
                    .firstOrNull { it.name == card.currentState.name }
                    ?: card.rules?.mainPart
            val abilityIds = cardData.abilityIds
            val keywordStrings = declaredFace?.keywords?.toList().orEmpty()
            val declarations = keywordStrings.take(abilityIds.size)
            val bindings = bindKeywordDeclarations(declarations, card.getKeywords().orEmpty())
            val categories = cardData.abilityCategories.takeIf { it.size == abilityIds.size }
            val slots = KeywordRowSlots.bind(declarations, bindings, abilityIds, rowKeywords, categories)
            val declarationCount = keywordStrings.size
            var enchantRow: Int? = null

            for ((declaration, kw) in bindings) {
                val slotIdx = slots[declaration] ?: continue
                val grpId = abilityIds[slotIdx].first
                if (kw.keyword == Keyword.ENCHANT) enchantRow = enchantRow ?: grpId
                val family = keywordFamily(kw)
                for (sa in kw.abilities) {
                    saMap[sa.definitionId] = grpId
                    keywordSlotIndices[sa.definitionId] = slotIdx
                    family?.let { keywordFamilies[AbilityDefinitionRef.SpellAbility(sa.definitionId)] = it }
                }
                for (trig in kw.triggers) {
                    triggerMap[trig.definitionId] = grpId
                    family?.let { keywordFamilies[AbilityDefinitionRef.Trigger(trig.definitionId)] = it }
                }
                for (st in kw.staticAbilities) {
                    staticMap[st.definitionId] = grpId
                    family?.let { keywordFamilies[AbilityDefinitionRef.StaticAbility(st.definitionId)] = it }
                }
            }
            // Without a named row, a missing keyword reserves its original position.
            // A live keyword neither pass could bind claims no row.
            val claimed =
                (0 until minOf(declarationCount, abilityIds.size)).mapNotNullTo(mutableSetOf()) {
                    slots[it] ?: it.takeIf { declaration -> declaration !in bindings }
                }
            return KeywordRows(declarationCount, claimed, bindings.filterKeys { it !in slots }.values.toList(), enchantRow)
        }

        /** Declared keyword count, the catalog rows those declarations occupy, and live keywords bound to no row. */
        private data class KeywordRows(
            val declarations: Int,
            val slots: Set<Int>,
            val unbound: List<KeywordInterface> = emptyList(),
            /** The row of the first Enchant keyword, which an Aura spell takes. */
            val enchantRow: Int? = null,
        ) {
            /** Trigger definitions of [unbound] keywords; they are not printed triggers and take no printed row. */
            val unboundTriggers: Set<Int> = unbound.flatMap { it.triggers }.mapTo(mutableSetOf()) { it.definitionId }

            /** Static definitions of [unbound] keywords; they are not printed statics and take no printed row. */
            val unboundStatics: Set<Int> = unbound.flatMap { it.staticAbilities }.mapTo(mutableSetOf()) { it.definitionId }
        }

        private fun bindKeywordDeclarations(
            declarations: List<String>,
            liveKeywords: Iterable<KeywordInterface>,
        ): Map<Int, KeywordInterface> {
            val remaining = liveKeywords.filter { it.isIntrinsic }.toMutableList()
            val bindings = mutableMapOf<Int, KeywordInterface>()
            // Identical declarations pair by occurrence order before any normalized family matching.
            for ((text, slots) in declarations.withIndex().groupBy { it.value.lowercase() }) {
                val exact = remaining.filter { it.original.equals(text, ignoreCase = true) }
                for ((slot, keyword) in slots.zip(exact)) {
                    bindings[slot.index] = keyword
                    remaining.remove(keyword)
                }
            }
            // Calculated keywords may change their original text; only an unambiguous remaining pair can bind.
            for ((slot, text) in declarations.withIndex()) {
                if (slot in bindings) continue
                val keyword = remaining.singleOrNull { matchesKeywordText(it, text) } ?: continue
                val matchingSlots = declarations.indices.filter { it !in bindings && matchesKeywordText(keyword, declarations[it]) }
                if (matchingSlots.size != 1) continue
                bindings[slot] = keyword
                remaining.remove(keyword)
            }
            return bindings
        }

        /**
         * Phase 2: Map non-mana activated SAs to abilityGrpIds by walking
         * [activatedSlotIndices] in order. Each indexed slot is presumed
         * to be an activated ability per upstream classification (Arena's
         * `Abilities.Category=1` for production data; positional fallback
         * for puzzle/test paths). Skipping non-activated slots prevents
         * the off-by-one bug where Arena's interleaved trigger/static
         * slots would shift activated SAs onto the wrong grpIds.
         */
        private fun mapActivatedAbilities(
            card: Card,
            abilityIds: List<Pair<Int, Int>>,
            activatedSlotIndices: List<Int>,
            saMap: MutableMap<Int, Int>,
        ) {
            val candidates =
                activationCandidates(card).filter {
                    it.definitionId !in saMap &&
                        it.isActivatedAbility &&
                        !isReconfigureUnattach(it) &&
                        (!it.isManaAbility() || it.manaPart == null)
                }
            // Some catalogs classify a mana-producing chain by its non-mana root.
            // Compare the remaining definitions to the remaining rows after keyword binding.
            val includeDeferredMana = activatedSlotIndices.size == candidates.size
            val printed = if (includeDeferredMana) candidates else candidates.filterNot { it.isManaAbility() }
            for ((ability, slot) in printed.zip(activatedSlotIndices)) {
                saMap[ability.definitionId] = abilityIds[slot].first
            }
        }

        private fun activationCandidates(card: Card): List<SpellAbility> {
            val abilities = card.spellAbilities.toMutableList()
            val seen = abilities.map { it.definitionId }.toMutableSet()
            for (sa in card.allSpellAbilities.orEmpty()) {
                if (sa.definitionId in seen) continue
                if (sa.isActivatedAbility && (!sa.isManaAbility() || sa.manaPart == null)) {
                    abilities.add(sa)
                    seen.add(sa.definitionId)
                }
            }
            return abilities
        }

        /** Unattach shares the card's reconfigure ability row with attach; only its offer carries the mode id. */
        private fun mapReconfigureUnattachAbilities(
            card: Card,
            saMap: MutableMap<Int, Int>,
        ) {
            val abilities = card.allSpellAbilities.orEmpty()
            val attachRow =
                abilities.firstNotNullOfOrNull { sa -> saMap[sa.definitionId]?.takeIf { SpellAbilityShapes.isReconfigureAttach(sa) } }
                    ?: KeywordAbilityIds.RECONFIGURE_UNATTACH
            for (sa in abilities) {
                if (isReconfigureUnattach(sa)) saMap[sa.definitionId] = attachRow
            }
        }

        /** Phase 3: Map mana abilities to mana slots, with legacy fallback to slot 0. */
        private fun mapManaAbilities(
            card: Card,
            abilityIds: List<Pair<Int, Int>>,
            manaSlotIndices: List<Int>,
            fallbackGrpId: Int,
            saMap: MutableMap<Int, Int>,
        ) {
            var idx = 0
            for (sa in card.manaAbilities ?: emptyList()) {
                if (!sa.isManaAbility() || !sa.isIntrinsic) continue
                if (sa.manaPart == null && sa.definitionId in saMap) continue
                val generatedGrpId = BasicLandAbilities.byTypeDerivedManaAbility(card, sa)
                if (generatedGrpId != null) {
                    saMap.putIfAbsent(sa.definitionId, generatedGrpId)
                    continue
                }
                val slotIdx = manaSlotIndices.getOrNull(idx)
                val grpId = if (slotIdx != null && slotIdx < abilityIds.size) abilityIds[slotIdx].first else fallbackGrpId
                saMap.putIfAbsent(sa.definitionId, grpId)
                idx++
            }
        }

        /** Map card-specific intrinsic triggers when Arena's remaining
         *  intrinsic slots line up with Forge's unclaimed triggers
         *  ([TriggerRows.printed]).
         *  Mixed static+trigger layouts keep the legacy fallback until CardData
         *  carries trigger/static categories separately. */
        private fun mapUnclaimedIntrinsicTriggers(
            card: Card,
            cardData: CardData,
            abilityIds: List<Pair<Int, Int>>,
            keywordRows: KeywordRows,
            chapterRows: Set<Int>,
            triggerMap: MutableMap<Int, Int>,
        ) {
            if (cardData.abilityKinds.size != abilityIds.size) return
            val keywordSlots = keywordRows.slots
            val granted = grantedTriggerDefinitions(card)
            val triggers =
                card.triggers
                    ?.filter {
                        it.isIntrinsic &&
                            it.definitionId !in granted &&
                            it.definitionId !in triggerMap &&
                            it.definitionId !in keywordRows.unboundTriggers
                    }.orEmpty()
            if (triggers.isEmpty()) return
            val intrinsicSlots =
                abilityIds.indices.filter { idx ->
                    idx !in keywordSlots &&
                        abilityIds[idx].first !in chapterRows &&
                        if (cardData.abilityCategories.size == abilityIds.size) {
                            cardData.abilityCategories[idx] == TRIGGER_CATEGORY
                        } else {
                            cardData.abilityKinds[idx] == SlotKind.Intrinsic
                        }
                }
            for ((definitionId, slotIdx) in TriggerRows.printed(triggers, intrinsicSlots)) {
                triggerMap[definitionId] = abilityIds[slotIdx].first
            }
        }

        /** Map card-specific static abilities when Arena's remaining
         *  intrinsic slots line up exactly with Forge's unclaimed statics. */
        private fun mapUnclaimedIntrinsicStatics(
            card: Card,
            cardData: CardData,
            abilityIds: List<Pair<Int, Int>>,
            keywordRows: KeywordRows,
            staticMap: MutableMap<Int, Int>,
        ) {
            if (cardData.abilityKinds.size != abilityIds.size) return
            val keywordSlots = keywordRows.slots
            val statics =
                card.staticAbilities
                    ?.filter { it.definitionId !in staticMap && it.definitionId !in keywordRows.unboundStatics }
                    .orEmpty()
            if (statics.isEmpty()) return
            val intrinsicSlots =
                abilityIds.indices.filter { idx ->
                    idx !in keywordSlots &&
                        if (cardData.abilityCategories.size == abilityIds.size) {
                            cardData.abilityCategories[idx] >= STATIC_CATEGORY_FLOOR
                        } else {
                            cardData.abilityKinds[idx] == SlotKind.Intrinsic
                        }
                }
            if (intrinsicSlots.size != statics.size) return
            for ((staticAbility, slotIdx) in statics.zip(intrinsicSlots)) {
                staticMap[staticAbility.definitionId] = abilityIds[slotIdx].first
            }
        }

        /** Legacy data without per-slot categories: map statics only when the
         * remaining post-keyword slots line up exactly after activated abilities. */
        private fun mapUnclaimedLegacyStatics(
            card: Card,
            cardData: CardData,
            abilityIds: List<Pair<Int, Int>>,
            keywordRows: KeywordRows,
            staticMap: MutableMap<Int, Int>,
        ) {
            if (cardData.abilityKinds.size == abilityIds.size) return
            val keywordSlots = keywordRows.slots
            val statics =
                card.staticAbilities
                    ?.filter { it.definitionId !in staticMap && it.definitionId !in keywordRows.unboundStatics }
                    .orEmpty()
            if (statics.isEmpty()) return
            val activatedCount =
                card.spellAbilities
                    ?.count { it.isActivatedAbility && it.isIntrinsic && !it.isManaAbility() } ?: 0
            val staticSlots = abilityIds.indices.filter { it !in keywordSlots }.drop(activatedCount)
            if (staticSlots.size != statics.size) return
            for ((staticAbility, slotIdx) in statics.zip(staticSlots)) {
                staticMap[staticAbility.definitionId] = abilityIds[slotIdx].first
            }
        }

        /** Phase 4: Unclaimed intrinsic statics and triggers fall back to slot 0; triggers only when given a fallback. */
        private fun mapUnclaimedIntrinsics(
            card: Card,
            fallbackGrpId: Int,
            triggerFallbackGrpId: Int?,
            staticMap: MutableMap<Int, Int>,
            triggerMap: MutableMap<Int, Int>,
        ) {
            for (st in card.staticAbilities ?: emptyList()) {
                if (!st.isIntrinsic) continue
                staticMap.putIfAbsent(st.definitionId, fallbackGrpId)
            }
            if (triggerFallbackGrpId == null) return
            val granted = grantedTriggerDefinitions(card)
            for (trig in card.triggers ?: emptyList()) {
                if (!trig.isIntrinsic || trig.definitionId in granted) continue
                triggerMap.putIfAbsent(trig.definitionId, triggerFallbackGrpId)
            }
        }

        private fun matchesKeywordText(
            kw: KeywordInterface,
            rulesText: String,
        ): Boolean {
            if (kw.original.equals(rulesText, ignoreCase = true)) return true
            val kwName = kw.keyword.toString()
            return rulesText.startsWith(kwName, ignoreCase = true)
        }

        private fun keywordFamily(keyword: KeywordInterface): AbilityKeywordFamily? = KEYWORD_FAMILIES[keyword.keyword]

        private fun reconfigureUnattachSlot(card: Card): List<SlotEntry> =
            if (card.allSpellAbilities.orEmpty().any { isReconfigureUnattach(it) }) {
                listOf(SlotEntry(KeywordAbilityIds.RECONFIGURE_UNATTACH, 0, SlotKind.Activated))
            } else {
                emptyList()
            }

        private fun isReconfigureUnattach(sa: SpellAbility): Boolean =
            sa.api == ApiType.Unattach && sa.getParam("PrecostDesc") == "Reconfigure"

        /**
         * The `abilityGrpId` an `Activate` offer of [ability] carries, given its ability [row].
         * Reconfigure's two modes are offered under their keyword ids while both put the card's
         * reconfigure ability on the stack (protocol: Reconfigure.mode-offers, Reconfigure.shared-stack-ability).
         */
        fun activationOfferGrpId(
            ability: SpellAbility,
            row: Int,
        ): Int {
            val original = generateSequence(ability) { it.originalAbility }.last()
            return when {
                SpellAbilityShapes.isReconfigureAttach(original) -> KeywordAbilityIds.RECONFIGURE_ATTACH
                isReconfigureUnattach(original) -> KeywordAbilityIds.RECONFIGURE_UNATTACH
                else -> row
            }
        }

        private const val STATION_THRESHOLD_ABILITY_ID_FLOOR = 60_000
        internal const val TRIGGER_CATEGORY = TRIGGER_ABILITY_CATEGORY
        private const val ACTIVATED_CATEGORY = 1
        internal const val STATIC_CATEGORY_FLOOR = STATIC_ABILITY_CATEGORY

        private val KEYWORD_FAMILIES =
            mapOf(
                Keyword.BACKUP to AbilityKeywordFamily.Backup,
                Keyword.MENTOR to AbilityKeywordFamily.Mentor,
            )
    }
}

/**
 * The identity a copied card's catalog gives [definition] when the copy's own catalog has no row for it: a copy that
 * keeps its own name, as Irma, Part-Time Mutant does, takes the copied card's abilities with their definitions but
 * not its catalog. Walks the chain of copied cards, latest copy effect first, and names the registry that answered.
 * A registry is built from a live card, so this asks the copied card as it is now and finds nothing once that card has
 * become a copy of something else. Modes don't have that limit: `ModalChoiceWindowCapture` asks the copied face.
 */
private fun copiedCardRow(
    miss: AbilityLookup.Missing,
    card: Card,
    definition: AbilityDefinitionRef.SpellAbility,
    cardDataLookup: (Card) -> CardData?,
    registryLookup: (Card, CardData?) -> AbilityRegistry?,
): Pair<AbilityRegistry, AbilityLookup.Resolved<ResolvedAbilityIdentity>>? {
    if (miss.reason != AbilityLookupMiss.NoRow) return null
    val (registry, identity) =
        card
            .copyChain()
            .firstNotNullOfOrNull { origin ->
                registryLookup(origin, cardDataLookup(origin))?.let { registry -> registry.resolve(definition)?.let { registry to it } }
            } ?: return null
    return registry to AbilityLookup.Resolved(identity, AbilityIdentitySource.CopiedCard)
}

/**
 * The catalog lists the kinds of all of the card's rows and its spell has no spell-effect row: a permanent
 * (whose category-4 row, if any, is a keyword such as Ascend), or an instant or sorcery listing none.
 */
private fun hasNoSpellEffectRow(cardData: CardData?): Boolean = cardData?.spellEffectRows()?.isEmpty() == true

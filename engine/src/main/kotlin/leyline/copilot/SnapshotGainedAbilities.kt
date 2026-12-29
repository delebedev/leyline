package leyline.copilot

import forge.game.ability.AbilityFactory
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardTraitChanges
import forge.game.card.CounterEnumType
import forge.game.keyword.Keyword
import forge.game.spellability.SpellAbility
import leyline.game.codes.DetailKeys
import leyline.game.data.CardData
import leyline.game.data.EvergreenKeywords
import leyline.game.data.forgeParams
import leyline.game.data.grantedTraitVariables
import leyline.game.mapping.ZoneMapper
import leyline.game.state.AbilityRegistry
import leyline.game.state.GameBridge
import leyline.game.state.resolveGrantedTrait
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

/** Abilities a permanent has gained. Forge derives those of static abilities again; a resolved effect has to be applied again. */
internal object SnapshotGainedAbilities {
    /**
     * Applies again what the resolved chapters of each Saga gave to that Saga for good, and returns the Sagas for
     * which the state does not say which chapters those are.
     *
     * An ability the state names on the Saga, or that is offered, proves its chapter resolved, and where the state
     * names what one chapter gave, an unnamed chapter gave nothing. Otherwise the lore counters say which chapters
     * have triggered, and the stack which of them are still to resolve. What another effect may have taken from the
     * Saga since is not given again. With read ahead, the counters do not say which chapters were skipped, so only
     * proven chapters are applied.
     */
    fun restoreChapters(
        gsm: GameStateMessage,
        prompt: GREToClientMessage?,
        bridge: GameBridge,
        cards: Map<Int, Card>,
    ): Set<Int> {
        val named = namedAbilities(gsm)
        val offered = offeredAbilities(gsm, prompt)
        val waiting = SnapshotStackImport.stackAbilities(gsm).mapTo(mutableSetOf()) { it.parentId to it.grpId }
        val uncertain = mutableSetOf<Int>()
        for ((instanceId, card) in cards) {
            if (!card.isInPlay) continue
            val lore = card.getCounters(CounterEnumType.LORE)
            val chapters = selfChangingChapters(card)
            if (chapters.isEmpty()) continue
            val readAhead = hasReadAhead(card)
            val given = chapters.associateWith { (_, effect) -> givenAbilities(bridge, card, effect).map { instanceId to it } }
            val stateNamesChapters = given.values.any { ids -> ids.any(named::contains) }
            for (chapter in chapters) {
                val (number, effect) = chapter
                val ids = given.getValue(chapter)
                val proven = ids.any { it in named || it in offered }
                val triggered = number <= lore
                val refuted = stateNamesChapters && ids.isNotEmpty()
                if (!proven && (!triggered || refuted || instanceId to chapterGrpId(bridge, card, number) in waiting)) continue
                if (!proven) uncertain += instanceId
                if (!proven && (readAhead || isTaken(card, effect))) continue
                // Only this part of the chapter: what follows it is not applied again.
                effect.copy(card, card.controller, false, true).resolve()
            }
        }
        return uncertain
    }

    /** Whether the Saga has read ahead from another card, or prints it, also when it has lost it since. */
    private fun hasReadAhead(card: Card): Boolean =
        card.hasKeyword(Keyword.READ_AHEAD) || card.currentState.hasIntrinsicKeyword(Keyword.READ_AHEAD)

    /**
     * Whether an effect that takes abilities, all of them or all but mana abilities, also takes what [effect] gives.
     * One that changes a land's type is kept elsewhere, and leaves these.
     */
    private fun isTaken(
        card: Card,
        effect: SpellAbility,
    ): Boolean {
        val takes =
            card.changedCardTraits
                .values()
                .filterIsInstance<CardTraitChanges>()
                .mapNotNull { it.remove }
        val given = activatedAbilities(card, effect)
        return takes.isNotEmpty() && (given.isEmpty() || given.any { ability -> takes.any { it.test(ability) } })
    }

    /** Each printed chapter with an effect that changes the Saga itself for good, also when another card took the chapters away. */
    private fun selfChangingChapters(card: Card): List<Pair<Int, SpellAbility>> =
        card.currentState.intrinsicKeywords
            .flatMap { it.triggers }
            .filter { it.isChapter }
            .sortedBy { it.chapter }
            .flatMap { chapter ->
                generateSequence(chapter.ensureAbility()) { it.subAbility }.filter(::changesItselfForGood).map { chapter.chapter to it }
            }

    /** The catalog ids of the abilities [effect] gives, as far as they are known. */
    private fun givenAbilities(
        bridge: GameBridge,
        card: Card,
        effect: SpellAbility,
    ): List<Int> {
        val activated = activatedAbilities(card, effect)
        val traits = grantedTraitVariables(effect.originalMapParams).keys
        if (traits.isNotEmpty()) {
            val rows = cardData(bridge, card)?.grantedTraitIds.orEmpty()
            return traits.mapNotNull { rows[forgeParams(card.getSVar(it))] }.ifEmpty { listOfNotNull(onlyGrant(bridge, card)) }
        }
        return activated.mapNotNull { abilityGrpId(bridge, it) }
    }

    /** The catalog id of the trigger or static ability a Saga gives itself, known where the catalog lists no other grant. */
    private fun onlyGrant(
        bridge: GameBridge,
        card: Card,
    ): Int? =
        cardData(bridge, card)
            ?.positionalHiddenRows
            ?.singleOrNull()
            ?.first

    private fun activatedAbilities(
        card: Card,
        effect: SpellAbility,
    ): List<SpellAbility> =
        effect
            .getParam("Abilities")
            ?.split(",")
            .orEmpty()
            .map { AbilityFactory.getAbility(card, it, effect) }

    private fun chapterGrpId(
        bridge: GameBridge,
        card: Card,
        chapter: Int,
    ): Int? = cardData(bridge, card)?.let { ZoneMapper.chapterGrpIdFromCardData(it, chapter) }

    /** The instance and ability ids of the abilities the state says a permanent has gained. */
    private fun namedAbilities(gsm: GameStateMessage): Set<Pair<Int, Int>> =
        gsm.persistentAnnotationsList
            .filter { AnnotationType.AddAbility_af5a in it.typeList }
            .flatMap { annotation ->
                val abilityIds = annotation.detailsList.filter { it.key == DetailKeys.GRPID }.flatMap { it.valueInt32List }
                annotation.affectedIdsList.flatMap { id -> abilityIds.map { id to it } }
            }.toSet()

    private fun offeredAbilities(
        gsm: GameStateMessage,
        prompt: GREToClientMessage?,
    ): Set<Pair<Int, Int>> {
        val request = prompt?.actionsAvailableReq
        val offers = gsm.actionsList.map { it.action } + request?.actionsList.orEmpty() + request?.inactiveActionsList.orEmpty()
        return offers.mapTo(mutableSetOf()) { it.instanceId to it.abilityGrpId }
    }

    private fun changesItselfForGood(effect: SpellAbility): Boolean =
        effect.api == ApiType.Animate && effect.getParam("Defined") == "Self" && effect.getParam("Duration") == "Permanent"

    /**
     * Reports the cards whose gained abilities the rebuilt board does not have, and the Sagas in [uncertainSagas],
     * for which the state does not say what their chapters gave.
     */
    fun fidelity(
        gsm: GameStateMessage,
        bridge: GameBridge,
        cards: Map<Int, Card>,
        uncertainSagas: Set<Int>,
    ): SnapshotFidelityFeature {
        val gained =
            namedAbilities(gsm).filter { (id, abilityId) ->
                cards[id]?.isInPlay == true && EvergreenKeywords.fromAbilityId(abilityId) == null
            }
        val rebuilt = gained.map { it.first }.distinct().associateWith { rebuiltGrants(bridge, cards.getValue(it)) }
        val lost = gained.filterNot { (id, abilityId) -> abilityId in rebuilt.getValue(id) }
        val uncertain = lost.mapTo(sortedSetOf()) { it.first } + uncertainSagas
        return SnapshotFidelityFeature(
            "gained_abilities",
            if (uncertain.isEmpty()) "carried" else "approximated",
            gained.size + uncertainSagas.size,
            uncertain.takeIf { it.isNotEmpty() }?.let {
                "${lost.size} abilities a permanent has gained could not be rebuilt; " +
                    "the state does not say what the chapters of ${uncertainSagas.size} Sagas gave them"
            },
            instanceIds = uncertain.sorted(),
        )
    }

    /** The catalog ids of the abilities and keywords [card] has gained on this board, from the cards that grant them. */
    private fun rebuiltGrants(
        bridge: GameBridge,
        card: Card,
    ): List<Int> {
        val added = card.changedCardTraits.values().filterIsInstance<CardTraitChanges>()
        val activated = added.flatMap { it.getAbilities() }.mapNotNull { abilityGrpId(bridge, it) }
        val keywords =
            card.changedCardKeywords
                .values()
                .flatMap { it.keywords }
                .mapNotNull { bridge.grantedKeywordAbilityGrpId(it, bridge::cardGrpId) }
        val traits = added.flatMap { it.getTriggers() + it.getStaticAbilities() + it.getReplacements() }
        val named = traits.mapNotNull { resolveGrantedTrait(card, it, { host -> cardData(bridge, host) }, bridge::abilityRegistryFor) }
        val gaveItselfAnother = named.isEmpty() && traits.isNotEmpty() && selfChangingChapters(card).isNotEmpty()
        return activated + keywords + named.map { it.abilityGrpId } +
            if (gaveItselfAnother) listOfNotNull(onlyGrant(bridge, card)) else emptyList()
    }

    /** Uses the read-only card lookup: rebuilt tokens and face-down cards often have no catalog card. */
    private fun abilityGrpId(
        bridge: GameBridge,
        ability: SpellAbility,
    ): Int? = AbilityRegistry.resolveSpellAbility(ability, { cardData(bridge, it) }, bridge::abilityRegistryFor)?.abilityGrpId

    private fun cardData(
        bridge: GameBridge,
        card: Card,
    ): CardData? = bridge.cardGrpId(card)?.let(bridge.cardRepository::findByGrpId)
}

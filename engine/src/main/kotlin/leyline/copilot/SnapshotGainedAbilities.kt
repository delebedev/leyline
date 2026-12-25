package leyline.copilot

import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CounterEnumType
import forge.game.keyword.Keyword
import forge.game.spellability.SpellAbility
import leyline.bridge.types.AbilityDefinitionRef
import leyline.game.codes.DetailKeys
import leyline.game.data.EvergreenKeywords
import leyline.game.state.GameBridge
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

/** Abilities a permanent has gained. Forge derives those of static abilities again; a resolved effect has to be applied again. */
internal object SnapshotGainedAbilities {
    /**
     * Applies again what the resolved chapters of each Saga gave to that Saga for good. Its lore counters say which
     * chapters have triggered, and the stack which of them are still to resolve. With read ahead, the counters do not
     * say which chapters were skipped, so nothing is applied.
     */
    fun restoreChapters(
        gsm: GameStateMessage,
        bridge: GameBridge,
        cards: Map<Int, Card>,
    ) {
        val waiting = SnapshotStackImport.stackAbilities(gsm).mapTo(mutableSetOf()) { it.parentId to it.grpId }
        for ((instanceId, card) in cards) {
            if (!card.isInPlay || !card.hasChapter() || card.hasKeyword(Keyword.READ_AHEAD)) continue
            val lore = card.getCounters(CounterEnumType.LORE)
            card.triggers
                .filter { it.isChapter && it.chapter <= lore }
                .filterNot { chapter ->
                    val identity = bridge.resolveAbilityIdentity(card, AbilityDefinitionRef.Trigger(chapter.definitionId))
                    instanceId to identity?.abilityGrpId in waiting
                }.sortedBy { it.chapter }
                .mapNotNull { it.ensureAbility() }
                .filter(::changesItselfForGood)
                .forEach { effect ->
                    effect.copy(card, card.controller, false, true).resolve()
                }
        }
    }

    private fun changesItselfForGood(effect: SpellAbility): Boolean =
        effect.api == ApiType.Animate && effect.getParam("Defined") == "Self" && effect.getParam("Duration") == "Permanent"

    /** Reports the cards whose gained abilities the rebuilt board does not have. */
    fun fidelity(
        gsm: GameStateMessage,
        bridge: GameBridge,
        cards: Map<Int, Card>,
    ): SnapshotFidelityFeature {
        val gained =
            gsm.persistentAnnotationsList
                .filter { AnnotationType.AddAbility_af5a in it.typeList }
                .flatMap { annotation ->
                    val abilityIds =
                        annotation.detailsList
                            .filter { it.key == DetailKeys.GRPID }
                            .flatMap { it.valueInt32List }
                            .filter { EvergreenKeywords.fromAbilityId(it) == null }
                    annotation.affectedIdsList.filter { cards[it]?.isInPlay == true }.flatMap { id -> abilityIds.map { id to it } }
                }.toSet()
        val lost = if (gained.isEmpty()) emptySet() else gained - rebuiltGrants(bridge)
        return SnapshotFidelityFeature(
            "gained_abilities",
            if (lost.isEmpty()) "carried" else "approximated",
            gained.size,
            lost.takeIf { it.isNotEmpty() }?.let { "${it.size} abilities a permanent has gained could not be rebuilt" },
            instanceIds = lost.map { it.first }.distinct().sorted(),
        )
    }

    /** The instance and ability ids of the grants this board has now. */
    private fun rebuiltGrants(bridge: GameBridge): Set<Pair<Int, Int>> {
        val facts = bridge.materializeEffectProjectionFacts()
        val abilities = facts.grantedAbilityEntries.map { it.forgeCardId to it.abilityGrpId }
        val keywords = facts.keywordEntries.mapNotNull { entry -> entry.abilityGrpId?.let { entry.forgeCardId to it } }
        return (abilities + keywords).mapTo(mutableSetOf()) { (card, abilityId) -> bridge.getOrAllocInstanceId(card).value to abilityId }
    }
}

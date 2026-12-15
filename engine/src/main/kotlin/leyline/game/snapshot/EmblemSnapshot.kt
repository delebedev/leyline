package leyline.game.snapshot

import forge.game.card.Card
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.StackAbilityKey
import leyline.game.codes.SlotKind
import leyline.game.data.CardData
import leyline.game.data.RingCatalog
import leyline.game.data.emblemAbilityVariables
import leyline.game.state.AbilityRegistry
import leyline.game.state.GameBridge

/** Stable emblem lineage and the abilities carried by its Command-zone object. */
data class EmblemSnapshot(
    val sourceGrpId: Int,
    val parentInstanceId: Int,
    val abilityGrpIds: List<Int>,
) {
    companion object {
        const val GRP_ID = 2

        /** Hidden source rows define emblem abilities, independently of its universal object identity. */
        fun abilityData(
            card: Card,
            bridge: GameBridge,
        ): CardData? {
            if (RingCatalog.isRing(card)) {
                return RingCatalog.source
            }
            if (!card.isEmblem) return null
            val lineage = bridge.emblemLineage(ForgeCardId(card.id))
            val creator = card.effectSourceAbility
            val sourceGrpId =
                lineage?.sourceGrpId
                    ?: (creator?.rootAbility?.let(AbilityRegistry::identitySource) ?: card.effectSource)?.let(bridge::resolveGrpId)
                    ?: return null
            val source = bridge.cardRepository.findByGrpId(sourceGrpId) ?: return null
            val rows =
                when {
                    lineage != null -> source.hiddenAbilityIds.filter { it.first in lineage.abilityGrpIds }
                    source.emblemAbilityIds.isEmpty() -> source.hiddenAbilityIds
                    creator == null -> source.hiddenAbilityIds.filter { it.first in source.emblemAbilityIds.values }
                    else ->
                        emblemAbilityVariables(creator::getParam).mapNotNull { (variable, _) ->
                            source.emblemAbilityIds[variable]?.let { it to it }
                        }
                }
            if (rows.isEmpty()) return null
            val categories = rows.mapNotNull { bridge.cardRepository.findAbilityInfo(it.first)?.category }
            return source.copy(
                abilityIds = rows,
                abilityKinds =
                    if (categories.size ==
                        rows.size
                    ) {
                        categories.map { if (it == 1) SlotKind.Activated else SlotKind.Intrinsic }
                    } else {
                        emptyList()
                    },
                abilityCategories = categories.takeIf { it.size == rows.size }.orEmpty(),
                hiddenAbilityIds = emptyList(),
            )
        }

        fun capture(
            card: Card,
            bridge: GameBridge,
        ): EmblemSnapshot? {
            if (RingCatalog.isRing(card)) return captureRing(card, bridge)
            if (!card.isEmblem) return null
            bridge.emblemLineage(ForgeCardId(card.id))?.let { return it }
            val source = card.effectSource ?: return null
            val data = abilityData(card, bridge) ?: return null
            val registry = bridge.abilityRegistryFor(card, data) ?: return null
            val ids =
                card.triggers.mapNotNull { registry.forTrigger(it.definitionId) } +
                    card.staticAbilities.mapNotNull { registry.forStaticAbility(it.definitionId) } +
                    card.spellAbilities.mapNotNull { registry.forSpellAbility(it) }
            return EmblemSnapshot(data.grpId, bridge.instanceId(source), ids.distinct())
        }

        private fun captureRing(
            card: Card,
            bridge: GameBridge,
        ): EmblemSnapshot {
            val ringId = ForgeCardId(card.id)
            val parent =
                bridge.emblemLineage(ringId)?.parentInstanceId
                    ?: bridge.eventCollector?.ringParentId(ringId)?.value
                    ?: card.game.stack.resolvingAbility?.takeIf { it.activatingPlayer == card.owner }?.let { resolving ->
                        val host = ForgeCardId(resolving.hostCard.id)
                        val key = if (resolving.isSpell) host else StackAbilityKey.of(resolving.id, host)
                        bridge.getOrAllocInstanceId(key).value
                    }
                    ?: 0
            return EmblemSnapshot(RingCatalog.SOURCE_GRP_ID, parent, RingCatalog.earnedAbilities(card))
        }
    }
}

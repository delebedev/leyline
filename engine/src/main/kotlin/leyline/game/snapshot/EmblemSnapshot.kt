package leyline.game.snapshot

import forge.game.card.Card
import forge.game.spellability.SpellAbility
import forge.game.trigger.Trigger
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.StackAbilityKey
import leyline.game.codes.SlotKind
import leyline.game.data.CardData
import leyline.game.data.MonarchCatalog
import leyline.game.data.RingCatalog
import leyline.game.data.emblemAbilityVariables
import leyline.game.state.AbilityRegistry
import leyline.game.state.GameBridge

/** Stable emblem lineage and the abilities carried by its Command-zone object. */
data class EmblemSnapshot(
    val sourceGrpId: Int,
    val parentInstanceId: Int,
    val abilityGrpIds: List<Int>,
    val nameId: Int = UNNAMED,
) {
    companion object {
        const val GRP_ID = 2
        private const val UNNAMED = 1

        /** An emblem Forge keeps as a plain effect card, with fixed client identities. */
        fun isRulesEmblem(card: Card): Boolean = RingCatalog.isRing(card) || MonarchCatalog.isMonarch(card)

        fun rulesEmblemSourceGrpId(card: Card): Int? =
            when {
                RingCatalog.isRing(card) -> RingCatalog.SOURCE_GRP_ID
                MonarchCatalog.isMonarch(card) -> MonarchCatalog.SOURCE_GRP_ID
                else -> null
            }

        fun rulesEmblemTriggerGrpId(
            card: Card,
            trigger: Trigger,
        ): Int? =
            when {
                RingCatalog.isRing(card) -> RingCatalog.triggerGrpId(trigger)
                MonarchCatalog.isMonarch(card) -> MonarchCatalog.triggerGrpId(trigger)
                else -> null
            }

        /** Hidden source rows define emblem abilities, independently of its universal object identity. */
        fun abilityData(
            card: Card,
            bridge: GameBridge,
        ): CardData? {
            if (RingCatalog.isRing(card)) {
                return RingCatalog.source
            }
            if (MonarchCatalog.isMonarch(card)) return MonarchCatalog.source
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
            if (MonarchCatalog.isMonarch(card)) return captureMonarch(card, bridge)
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
                    ?: card.game.stack.resolvingAbility
                        ?.takeIf { it.activatingPlayer == card.owner }
                        ?.let { resolvingInstanceId(it, bridge) }
                    ?: 0
            return EmblemSnapshot(RingCatalog.SOURCE_GRP_ID, parent, RingCatalog.earnedAbilities(card))
        }

        /**
         * One client emblem follows the title, while Forge has an effect card for each player who has held it:
         * a later holder's card takes the first one's instance and lineage.
         */
        fun captureMonarch(
            card: Card,
            bridge: GameBridge,
        ): EmblemSnapshot {
            val cardId = ForgeCardId(card.id)
            bridge.emblemLineage(cardId)?.let { return it }
            val first = bridge.emblemLineageOf(MonarchCatalog.SOURCE_GRP_ID)
            if (first != null) bridge.aliasInstanceId(first.key, cardId)
            val emblem =
                first?.value ?: EmblemSnapshot(
                    sourceGrpId = MonarchCatalog.SOURCE_GRP_ID,
                    parentInstanceId =
                        card.game.stack.resolvingAbility
                            ?.let { resolvingInstanceId(it, bridge) } ?: 0,
                    abilityGrpIds = MonarchCatalog.abilityIds,
                    nameId = MonarchCatalog.TITLE_ID,
                )
            bridge.recordEmblemLineage(cardId, emblem)
            return emblem
        }

        private fun resolvingInstanceId(
            resolving: SpellAbility,
            bridge: GameBridge,
        ): Int {
            val host = ForgeCardId(resolving.hostCard.id)
            val key = if (resolving.isSpell) host else StackAbilityKey.of(resolving.id, host)
            return bridge.getOrAllocInstanceId(key).value
        }
    }
}

package leyline.copilot

import forge.game.Game
import forge.game.GameEntity
import forge.game.card.Card
import forge.game.spellability.SpellAbility
import forge.game.spellability.SpellAbilityStackInstance
import forge.game.trigger.WrappedAbility
import forge.game.zone.MagicStack
import leyline.bridge.types.AbilityDefinitionRef
import leyline.bridge.types.SeatId
import leyline.game.codes.DetailKeys
import leyline.game.state.GameBridge
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.ZoneType
import java.util.Collections
import java.util.Deque
import java.util.WeakHashMap

/**
 * Imports the `Ability` objects of a snapshot's Stack onto the hydrated game's stack as Forge
 * abilities (protocol: object_type/Ability).
 *
 * Each entry is the parent card's trigger or activated ability whose catalog row equals the
 * object's `grpId`, controlled by the object's controller, with its `TargetSpec` targets when the
 * state carries them. The stack instance takes the object's instance ID, and [importedAbility]
 * finds it by that ID, so a prompt naming the ability as its source consults it. Only IDs this
 * import recorded for a game resolve, so Forge's own stack IDs in a hosted game never match.
 *
 * Entries are imported as state, not cast: no costs, no cast triggers, and no target legality
 * check, because a pending target prompt is still choosing the targets the entry needs. Triggering
 * objects and remembered values are not carried. An object whose parent or row cannot be resolved
 * is skipped.
 */
internal object SnapshotStackImport {
    private val log = LoggerFactory.getLogger(SnapshotStackImport::class.java)

    // Values hold no reference to their game, so a torn-down hydrated game stays collectable.
    private val importedIdsByGame = Collections.synchronizedMap(WeakHashMap<Game, Set<Int>>())

    /** The stack ability imported into [game] for the snapshot object [instanceId]. */
    fun importedAbility(
        game: Game,
        instanceId: Int,
    ): SpellAbility? {
        if (importedIdsByGame[game]?.contains(instanceId) != true) return null
        return game.stack.firstOrNull { it.id == instanceId }?.spellAbility
    }

    /** Ability objects on the snapshot's Stack, bottom first. */
    fun stackAbilities(gsm: GameStateMessage): List<GameObjectInfo> {
        val stackZone = gsm.zonesList.firstOrNull { it.type == ZoneType.Stack } ?: return emptyList()
        val abilities =
            gsm.gameObjectsList
                .filter { it.type == GameObjectType.Ability && it.zoneId == stackZone.zoneId }
                .associateBy { it.instanceId }
        // The zone lists its top object first.
        return stackZone.objectInstanceIdsList.mapNotNull { abilities[it] }.reversed()
    }

    /** Push each resolvable stack ability; returns the instance IDs imported. */
    fun import(
        gsm: GameStateMessage,
        bridge: GameBridge,
        cards: Map<Int, Card>,
    ): Set<Int> {
        val game = bridge.getGame() ?: return emptySet()
        val imported = linkedSetOf<Int>()
        for (obj in stackAbilities(gsm)) {
            val ability = abilityFor(obj, bridge, cards)
            if (ability == null) {
                log.debug("Stack ability iid={} grpId={} has no resolvable definition", obj.instanceId, obj.grpId)
                continue
            }
            restoreTargets(gsm, obj.instanceId, ability, bridge, cards)
            stackDeque(game.stack).addFirst(SpellAbilityStackInstance(ability, obj.instanceId))
            imported += obj.instanceId
        }
        if (imported.isNotEmpty()) {
            importedIdsByGame[game] = imported
            game.updateStackForView()
        }
        return imported
    }

    /**
     * Imported stack abilities count as carried. Stack cards, which ride the hand line or are
     * dropped, and stack abilities with no resolvable definition stay approximated.
     */
    fun fidelity(
        stackCardCount: Int,
        stackAbilityIds: Set<Int>,
        importedIds: Set<Int>,
    ): SnapshotFidelityFeature {
        val skipped = stackAbilityIds - importedIds
        val approximated = stackCardCount + skipped.size
        return SnapshotFidelityFeature(
            "stack",
            if (approximated == 0) "carried" else "approximated",
            approximated,
            approximated.takeIf { it > 0 }?.let {
                "consult-seat stack cards ride the hand line; opponent stack cards and unresolvable stack abilities are dropped"
            },
            instanceIds = skipped.sorted(),
        )
    }

    private fun abilityFor(
        obj: GameObjectInfo,
        bridge: GameBridge,
        cards: Map<Int, Card>,
    ): SpellAbility? {
        val host = cards[obj.parentId] ?: return null
        val controller = bridge.getPlayer(SeatId(obj.controllerSeatId)) ?: return null
        host.triggers
            .firstOrNull { bridge.resolveAbilityIdentity(host, AbilityDefinitionRef.Trigger(it.definitionId))?.abilityGrpId == obj.grpId }
            ?.let { trigger ->
                val effect = trigger.ensureAbility()?.copy(host, controller, false, true) ?: return null
                effect.setTrigger(trigger)
                effect.stackDescription = effect.toString()
                return WrappedAbility(trigger, effect, null)
            }
        return host.spellAbilities
            .firstOrNull { !it.isSpell && bridge.resolveAbilityIdentity(host, it)?.abilityGrpId == obj.grpId }
            ?.copy(host, controller, false, true)
    }

    /** Re-add each `TargetSpec` group's targets to the matching targeting ability in the chain. */
    private fun restoreTargets(
        gsm: GameStateMessage,
        abilityId: Int,
        ability: SpellAbility,
        bridge: GameBridge,
        cards: Map<Int, Card>,
    ) {
        val targeting =
            generateSequence((ability as? WrappedAbility)?.wrappedAbility ?: ability) { it.subAbility }
                .filter { it.usesTargeting() }
                .toList()
        val groups =
            gsm.persistentAnnotationsList
                .filter { AnnotationType.TargetSpec in it.typeList && it.affectorId == abilityId }
        for (group in groups) {
            val index =
                group.detailsList
                    .firstOrNull { it.key == DetailKeys.INDEX }
                    ?.valueInt32List
                    ?.firstOrNull() ?: continue
            val sa = targeting.getOrNull(index - 1) ?: continue
            for (id in group.affectedIdsList) {
                val target: GameEntity = cards[id] ?: bridge.getPlayer(SeatId(id)) ?: continue
                sa.targets.add(target)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun stackDeque(stack: MagicStack): Deque<SpellAbilityStackInstance> {
        val field = MagicStack::class.java.getDeclaredField("stack")
        field.isAccessible = true
        return field.get(stack) as Deque<SpellAbilityStackInstance>
    }
}

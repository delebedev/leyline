package leyline.copilot

import forge.game.Game
import forge.game.GameEntity
import forge.game.ability.AbilityUtils
import forge.game.card.Card
import forge.game.player.Player
import forge.game.spellability.AbilitySub
import forge.game.spellability.SpellAbility
import forge.game.spellability.SpellAbilityStackInstance
import forge.game.trigger.Trigger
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
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.Deque
import java.util.WeakHashMap

/**
 * Imports the `Ability` objects of a snapshot's Stack onto the hydrated game's stack as Forge
 * abilities (protocol: object_type/Ability).
 *
 * Each entry is the parent card's trigger or activated ability whose catalog row equals the
 * object's `grpId`, controlled by the object's controller, with its `TargetSpec` targets when the
 * state carries them. The stack instance takes the object's instance ID. [importedAbility] maps
 * that ID to the instance this import pushed, by reference, so a prompt naming the ability as its
 * source consults it, and a Forge stack entry that happens to share the ID never answers.
 *
 * Entries are imported as state, not cast: no costs, no cast triggers, and no target legality
 * check, because a pending target prompt is still choosing the targets the entry needs. Triggering
 * objects and remembered values are not carried. An object whose parent or row cannot be resolved,
 * or whose import fails, is skipped and counts as approximated.
 */
internal object SnapshotStackImport {
    private val log = LoggerFactory.getLogger(SnapshotStackImport::class.java)

    // Every hydrated game is recorded, with or without imports. Values hold their stack instances
    // weakly, so they keep no path to the game and a torn-down hydrated game stays collectable.
    private val importedByGame =
        Collections.synchronizedMap(WeakHashMap<Game, Map<Int, WeakReference<SpellAbilityStackInstance>>>())

    // In the zone's order, top object first.
    private val stackIdsByGame = Collections.synchronizedMap(WeakHashMap<Game, Set<Int>>())

    /** Outcome of one import: the entries pushed, and those whose `TargetSpec` targets were only partly restored. */
    data class Result(
        val imported: Set<Int> = emptySet(),
        val partlyTargeted: Set<Int> = emptySet(),
    )

    /** True when [game] was hydrated from a snapshot, rather than hosted. */
    fun isHydrated(game: Game): Boolean = importedByGame.containsKey(game)

    /** Whether the snapshot [game] was hydrated from had [instanceId] on its Stack; a spell there is rebuilt in hand. */
    fun wasOnStack(
        game: Game,
        instanceId: Int,
    ): Boolean = stackIdsByGame[game].orEmpty().contains(instanceId)

    /** The stack ability imported into [game] for the snapshot object [instanceId], while it is still on the stack. */
    fun importedAbility(
        game: Game,
        instanceId: Int,
    ): SpellAbility? {
        val entry = importedByGame[game]?.get(instanceId)?.get() ?: return null
        return entry.spellAbility.takeIf { game.stack.any { it === entry } }
    }

    /**
     * Runs [ask] with the entry imported for [instanceId] off [game]'s stack, if it is choosing its first targets.
     * A snapshot shows an ability on top of the Stack while it does, but Forge puts it there afterwards, and its
     * AI reads whether the stack is empty. An ability whose targets are being changed stays on the stack: it lies
     * below the spell or ability that changes them.
     */
    fun <T> offStack(
        game: Game,
        instanceId: Int,
        ask: () -> T,
    ): T {
        val entry = importedByGame[game]?.get(instanceId)?.get()
        if (entry == null || stackIdsByGame[game]?.firstOrNull() != instanceId) return ask()
        val stack = stackDeque(game.stack)
        val entries = stack.toList()
        stack.removeIf { it === entry }
        return try {
            ask()
        } finally {
            stack.clear()
            stack.addAll(entries)
        }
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

    /** Push each resolvable stack ability and mark [bridge]'s game as hydrated. */
    fun import(
        gsm: GameStateMessage,
        bridge: GameBridge,
        cards: Map<Int, Card>,
    ): Result {
        val game = bridge.getGame() ?: return Result()
        val imported = linkedMapOf<Int, WeakReference<SpellAbilityStackInstance>>()
        val partlyTargeted = mutableSetOf<Int>()
        val stackObjectIds =
            gsm.zonesList
                .filter { it.type == ZoneType.Stack }
                .flatMap { it.objectInstanceIdsList }
                .toSet()
        for (obj in stackAbilities(gsm)) {
            runCatching {
                val ability = abilityFor(obj, bridge, cards)
                if (ability == null) {
                    log.debug("Stack ability iid={} grpId={} has no resolvable definition", obj.instanceId, obj.grpId)
                    return@runCatching
                }
                val complete = restoreTargets(gsm, obj.instanceId, ability, bridge, cards, stackObjectIds)
                val entry = SpellAbilityStackInstance(ability, obj.instanceId)
                stackDeque(game.stack).addFirst(entry)
                imported[obj.instanceId] = WeakReference(entry)
                if (!complete) partlyTargeted += obj.instanceId
            }.onFailure { log.warn("Stack ability iid={} grpId={} could not be imported", obj.instanceId, obj.grpId, it) }
        }
        importedByGame[game] = imported
        stackIdsByGame[game] = stackObjectIds
        if (imported.isNotEmpty()) game.updateStackForView()
        return Result(imported.keys, partlyTargeted)
    }

    /**
     * Fully targeted imported stack abilities count as carried. Stack cards, which ride the hand line
     * or are dropped, skipped stack abilities, and partly targeted ones stay approximated.
     */
    fun fidelity(
        stackCardCount: Int,
        stackAbilityIds: Set<Int>,
        result: Result,
    ): SnapshotFidelityFeature {
        val dropped = stackAbilityIds - result.imported
        val skipped = dropped + result.partlyTargeted
        val approximated = stackCardCount + skipped.size
        val notes =
            listOfNotNull(
                "consult-seat stack cards ride the hand line; opponent stack cards are dropped".takeIf { stackCardCount > 0 },
                "unresolvable stack abilities are dropped".takeIf { dropped.isNotEmpty() },
                "some stack abilities lack targets".takeIf { result.partlyTargeted.isNotEmpty() },
            )
        return SnapshotFidelityFeature(
            "stack",
            if (approximated == 0) "carried" else "approximated",
            approximated,
            notes.takeIf { it.isNotEmpty() }?.joinToString("; "),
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
            ?.let { trigger -> return wrappedTrigger(trigger, host, controller) }
        return host.spellAbilities
            .firstOrNull { !it.isSpell && bridge.resolveAbilityIdentity(host, it)?.abilityGrpId == obj.grpId }
            ?.copy(host, controller, false, true)
    }

    /**
     * Wrap [trigger]'s effect the way Forge's trigger handler does when the trigger fires: the
     * optional flag and its decider follow `OptionalDecider` and the effect's cost, and the
     * snapshot's controller activates it.
     */
    private fun wrappedTrigger(
        trigger: Trigger,
        host: Card,
        controller: Player,
    ): SpellAbility? {
        val effect = trigger.ensureAbility()?.copy(host, controller, false, true) ?: return null
        effect.setTrigger(trigger)
        effect.stackDescription = effect.toString()
        val cost = effect.getParam("Cost")
        val decider =
            when {
                trigger.hasParam("OptionalDecider") ->
                    AbilityUtils.getDefinedPlayers(host, trigger.getParam("OptionalDecider"), effect).firstOrNull()
                effect is AbilitySub || cost == null || cost == "0" || effect.payCosts?.isMandatory == true -> null
                else -> controller
            }
        effect.isOptionalTrigger = trigger.hasParam("OptionalDecider") || decider != null
        return WrappedAbility(trigger, effect, decider).also { it.activatingPlayer = controller }
    }

    /**
     * Re-add each `TargetSpec` group's targets to the matching targeting ability in the chain.
     * Returns false when a group or a target could not be placed. A target that is itself on the
     * stack is not placed: the projection holds no stack object to point at.
     */
    private fun restoreTargets(
        gsm: GameStateMessage,
        abilityId: Int,
        ability: SpellAbility,
        bridge: GameBridge,
        cards: Map<Int, Card>,
        stackObjectIds: Set<Int>,
    ): Boolean {
        var complete = true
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
                    ?.firstOrNull()
            val sa = index?.let { targeting.getOrNull(it - 1) }
            if (sa == null) {
                complete = false
                continue
            }
            for (id in group.affectedIdsList) {
                val target: GameEntity? = if (id in stackObjectIds) null else cards[id] ?: bridge.getPlayer(SeatId(id))
                if (target == null) complete = false else sa.targets.add(target)
            }
        }
        return complete
    }

    @Suppress("UNCHECKED_CAST")
    internal fun stackDeque(stack: MagicStack): Deque<SpellAbilityStackInstance> {
        val field = MagicStack::class.java.getDeclaredField("stack")
        field.isAccessible = true
        return field.get(stack) as Deque<SpellAbilityStackInstance>
    }
}

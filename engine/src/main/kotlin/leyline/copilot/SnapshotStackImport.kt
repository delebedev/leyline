package leyline.copilot

import forge.game.Game
import forge.game.GameObject
import forge.game.ability.AbilityKey
import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.player.Player
import forge.game.spellability.AbilitySub
import forge.game.spellability.SpellAbility
import forge.game.spellability.SpellAbilityStackInstance
import forge.game.spellability.SpellPermanent
import forge.game.trigger.Trigger
import forge.game.trigger.TriggerType
import forge.game.trigger.WrappedAbility
import forge.game.zone.MagicStack
import leyline.bridge.types.AbilityDefinitionRef
import leyline.bridge.types.SeatId
import leyline.game.codes.DetailKeys
import leyline.game.state.GameBridge
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.ZoneType
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.Deque
import java.util.WeakHashMap

/**
 * Imports the `Ability` objects of a snapshot's Stack, and the spells [spells] picks, onto the hydrated
 * game's stack as Forge abilities (protocol: object_type/Ability).
 *
 * An ability's entry is the parent card's trigger or activated ability whose catalog row equals the
 * object's `grpId`; a spell's is the card's own spell, with the card in Forge's stack zone. Both are
 * controlled by the object's controller, with their `TargetSpec` targets when the state carries them.
 * The stack instance takes the object's instance ID. [importedAbility] maps that ID to the instance this
 * import pushed, by reference, so a prompt naming the ability as its source consults it, and a Forge
 * stack entry that happens to share the ID never answers.
 *
 * Entries are imported as state, not cast: no costs, no cast triggers, and no target legality
 * check, because a pending target prompt is still choosing the targets the entry needs. Other triggering
 * objects, remembered values, and the X, kicker and modes of a spell are not carried. An object whose parent
 * or row cannot be resolved, or whose import fails, is skipped and counts as approximated.
 */
internal object SnapshotStackImport {
    private val log = LoggerFactory.getLogger(SnapshotStackImport::class.java)

    // Every hydrated game is recorded, with or without imports. Values hold their stack instances
    // weakly, so they keep no path to the game and a torn-down hydrated game stays collectable.
    private val importedByGame =
        Collections.synchronizedMap(WeakHashMap<Game, Map<Int, WeakReference<SpellAbilityStackInstance>>>())

    // In the zone's order, top object first.
    private val stackIdsByGame = Collections.synchronizedMap(WeakHashMap<Game, Set<Int>>())

    /**
     * Outcome of one import: the entries pushed, those whose `TargetSpec` targets were only partly restored,
     * and the spells that lack a choice made as they were cast.
     */
    data class Result(
        val imported: Set<Int> = emptySet(),
        val partlyTargeted: Set<Int> = emptySet(),
        val withoutChoices: Set<Int> = emptySet(),
    )

    /** True when [game] was hydrated from a snapshot, rather than hosted. */
    fun isHydrated(game: Game): Boolean = importedByGame.containsKey(game)

    /**
     * Whether the snapshot [game] was hydrated from had [instanceId] on its Stack. A spell there that [spells]
     * leaves out is rebuilt in hand.
     */
    fun wasOnStack(
        game: Game,
        instanceId: Int,
    ): Boolean = stackIdsByGame[game].orEmpty().contains(instanceId)

    /** The stack ability or spell imported into [game] for the snapshot object [instanceId], while it is still on the stack. */
    fun importedAbility(
        game: Game,
        instanceId: Int,
    ): SpellAbility? {
        val entry = importedByGame[game]?.get(instanceId)?.get() ?: return null
        return entry.spellAbility.takeIf { game.stack.any { it === entry } }
    }

    /** What is on top of the snapshot's Stack, if it could be imported. */
    fun topAbility(game: Game): SpellAbility? = stackIdsByGame[game]?.firstOrNull()?.let { importedAbility(game, it) }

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

    /** The objects of [type] on the snapshot's Stack, bottom first. */
    private fun stackObjects(
        gsm: GameStateMessage,
        vararg type: GameObjectType,
    ): List<GameObjectInfo> {
        val stackZone = gsm.zonesList.firstOrNull { it.type == ZoneType.Stack } ?: return emptyList()
        val objects =
            gsm.gameObjectsList
                .filter { it.type in type && it.zoneId == stackZone.zoneId }
                .associateBy { it.instanceId }
        // The zone lists its top object first.
        return stackZone.objectInstanceIdsList.mapNotNull { objects[it] }.reversed()
    }

    /** Ability objects on the snapshot's Stack, bottom first. */
    fun stackAbilities(gsm: GameStateMessage): List<GameObjectInfo> = stackObjects(gsm, GameObjectType.Ability)

    /**
     * The spells on the snapshot's Stack that belong on Forge's, bottom first: the opponent's, and those of
     * [consultSeat] once it has priority again or may decline a payment, as for a counterspell.
     * Any other [prompt] can come in the middle of a cast, so the seat's own spell then stays in hand, where its
     * ability can be rebuilt.
     */
    fun spells(
        gsm: GameStateMessage,
        consultSeat: Int,
        prompt: GREToClientMessage?,
    ): List<GameObjectInfo> {
        val castIsOver = prompt?.hasActionsAvailableReq() == true || prompt?.isOptionalPayment() == true
        return stackObjects(gsm, GameObjectType.Card).filter { castIsOver || it.controllerSeatId != consultSeat }
    }

    /**
     * Moves the placed cards of [spells] to Forge's stack zone, without the events of a cast. A card cast
     * by another face, such as an adventure or a modal back face, turns to the face the object names.
     */
    fun placeSpells(
        bridge: GameBridge,
        cards: Map<Int, Card>,
        spells: List<GameObjectInfo>,
    ) {
        val game = bridge.getGame() ?: return
        for (spell in spells) {
            val card = cards[spell.instanceId] ?: continue
            val name = bridge.cardRepository.findNameByGrpId(spell.grpId)
            card.states.firstOrNull { card.getState(it).name == name }?.let { card.setState(it, true) }
            card.zone.remove(card)
            if (spellOf(card) != null) game.stackZone.add(card)
        }
    }

    /** A permanent cast transformed, such as with disturb, lists no spell on that face, so it gets the one Forge would derive. */
    private fun spellOf(card: Card): SpellAbility? =
        card.spellAbilities.firstOrNull { it.isSpell }
            ?: card.currentState.auraSpell
            ?: SpellPermanent(card, card.currentState).takeIf { card.isPermanent && !card.isLand }

    /**
     * Push each resolvable stack ability and each of the placed [spellIds], and mark [bridge]'s game as hydrated.
     */
    fun import(
        gsm: GameStateMessage,
        bridge: GameBridge,
        cards: Map<Int, Card>,
        spellIds: Set<Int> = emptySet(),
    ): Result {
        val game = bridge.getGame() ?: return Result()
        val imported = linkedMapOf<Int, WeakReference<SpellAbilityStackInstance>>()
        val partlyTargeted = mutableSetOf<Int>()
        val withoutChoices = mutableSetOf<Int>()
        val stackObjectIds =
            gsm.zonesList
                .filter { it.type == ZoneType.Stack }
                .flatMap { it.objectInstanceIdsList }
                .toSet()
        val onStack =
            stackObjects(gsm, GameObjectType.Ability, GameObjectType.Card).filter {
                it.type == GameObjectType.Ability ||
                    it.instanceId in spellIds
            }
        for (obj in onStack) {
            runCatching {
                val ability = if (obj.type == GameObjectType.Card) spellFor(obj, bridge, cards) else abilityFor(obj, bridge, cards)
                if (ability == null) {
                    log.debug("Stack object iid={} grpId={} has no resolvable definition", obj.instanceId, obj.grpId)
                    return@runCatching
                }
                val importedBelow = { id: Int -> imported[id]?.get()?.spellAbility }
                restoreTargetingSource(gsm, obj.instanceId, ability, importedBelow)
                val complete = restoreTargets(gsm, obj.instanceId, ability, bridge, cards, stackObjectIds, importedBelow)
                val entry = SpellAbilityStackInstance(ability, obj.instanceId)
                stackDeque(game.stack).addFirst(entry)
                imported[obj.instanceId] = WeakReference(entry)
                if (!complete) partlyTargeted += obj.instanceId
                if (ability.isSpell && hasCastChoices(gsm, obj.instanceId, ability)) withoutChoices += obj.instanceId
            }.onFailure { log.warn("Stack object iid={} grpId={} could not be imported", obj.instanceId, obj.grpId, it) }
        }
        importedByGame[game] = imported
        stackIdsByGame[game] = stackObjectIds
        if (imported.isNotEmpty()) game.updateStackForView()
        return Result(imported.keys, partlyTargeted, withoutChoices)
    }

    /** Whether X, a kicker, a mode or another casting option was chosen for [spell]. */
    private fun hasCastChoices(
        gsm: GameStateMessage,
        spellId: Int,
        spell: SpellAbility,
    ): Boolean =
        spell.api == ApiType.Charm ||
            spell.payCosts?.hasXInAnyCostPart() == true ||
            gsm.persistentAnnotationsList.any { AnnotationType.CastingTimeOption in it.typeList && spellId in it.affectedIdsList }

    /**
     * Imported entries count as carried when they have all their targets and choices. The rest, skipped
     * entries, and the consult seat's own stack cards that ride the hand line stay approximated.
     */
    fun fidelity(
        ownStackCardCount: Int,
        importableIds: Set<Int>,
        result: Result,
    ): SnapshotFidelityFeature {
        val dropped = importableIds - result.imported
        val skipped = dropped + result.partlyTargeted + result.withoutChoices
        val approximated = ownStackCardCount + skipped.size
        val notes =
            listOfNotNull(
                "consult-seat stack cards ride the hand line".takeIf { ownStackCardCount > 0 },
                "unresolvable stack abilities and spells are dropped".takeIf { dropped.isNotEmpty() },
                "some stack entries lack targets".takeIf { result.partlyTargeted.isNotEmpty() },
                "some spells lack their X, kicker or modes".takeIf { result.withoutChoices.isNotEmpty() },
            )
        return SnapshotFidelityFeature(
            "stack",
            if (approximated == 0) "carried" else "approximated",
            approximated,
            notes.takeIf { it.isNotEmpty() }?.joinToString("; "),
            instanceIds = skipped.sorted(),
        )
    }

    private fun spellFor(
        obj: GameObjectInfo,
        bridge: GameBridge,
        cards: Map<Int, Card>,
    ): SpellAbility? {
        val card = cards[obj.instanceId] ?: return null
        val controller = bridge.getPlayer(SeatId(obj.controllerSeatId)) ?: return null
        val spell = spellOf(card)?.copy(card, controller, false, true) ?: return null
        spell.activatingPlayer = controller
        spell.stackDescription = spell.toString()
        card.setCastSA(spell)
        return spell
    }

    private fun abilityFor(
        obj: GameObjectInfo,
        bridge: GameBridge,
        cards: Map<Int, Card>,
    ): SpellAbility? {
        val host = cards[obj.parentId] ?: return null
        val controller = bridge.getPlayer(SeatId(obj.controllerSeatId)) ?: return null
        host.triggers
            .firstOrNull { triggerGrpId(it, host, bridge) == obj.grpId }
            ?.let { trigger -> return wrappedTrigger(trigger, host, controller) }
        return host.spellAbilities
            .firstOrNull { !it.isSpell && bridge.resolveAbilityIdentity(host, it)?.abilityGrpId == obj.grpId }
            ?.copy(host, controller, false, true)
    }

    /** The ability id of [trigger], which may come with a keyword another card gives [host], such as ward. */
    private fun triggerGrpId(
        trigger: Trigger,
        host: Card,
        bridge: GameBridge,
    ): Int? =
        bridge.resolveAbilityIdentity(host, AbilityDefinitionRef.Trigger(trigger.definitionId))?.abilityGrpId
            ?: trigger.ensureAbility()?.let(bridge.abilityIdentities::grantedKeywordAbilityGrpId)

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
     * Tells a trigger on becoming the target, such as ward, which entry did the targeting. The state names it
     * (protocol: Ward.triggering-object).
     */
    private fun restoreTargetingSource(
        gsm: GameStateMessage,
        abilityId: Int,
        ability: SpellAbility,
        importedBelow: (Int) -> SpellAbility?,
    ) {
        val trigger = ability.trigger?.takeIf { it.mode == TriggerType.BecomesTarget } ?: return
        val source =
            gsm.persistentAnnotationsList
                .filter { AnnotationType.TriggeringObject in it.typeList && it.affectorId == abilityId }
                .flatMap { it.affectedIdsList }
                .firstNotNullOfOrNull(importedBelow) ?: return
        ability.setTriggeringObject(AbilityKey.Source, source.hostCard)
        ability.setTriggeringObject(AbilityKey.SourceSA, source)
        ability.setTriggeringObject(AbilityKey.Target, trigger.hostCard)
    }

    /**
     * Re-add each `TargetSpec` group's targets to the matching targeting ability in the chain.
     * Returns false when a group or a target could not be placed. A target that is itself on the
     * stack is placed only when it was imported before this entry ([importedBelow]).
     */
    private fun restoreTargets(
        gsm: GameStateMessage,
        abilityId: Int,
        ability: SpellAbility,
        bridge: GameBridge,
        cards: Map<Int, Card>,
        stackObjectIds: Set<Int>,
        importedBelow: (Int) -> SpellAbility?,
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
                val target: GameObject? = if (id in stackObjectIds) importedBelow(id) else cards[id] ?: bridge.getPlayer(SeatId(id))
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

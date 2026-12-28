package leyline.game.annotations

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.bridge.types.toWireId
import leyline.game.codes.CounterTypes
import leyline.game.event.GameEvent
import leyline.game.event.combatDamageFact
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.CounterType
import wotc.mtgo.gre.external.messaging.Messages.Step
import kotlin.collections.iterator

/**
 * Result of combat damage annotation generation.
 * [hasCombatDamage] signals that turnInfo should be overridden to the combat damage step.
 * [damagedThisTurnPersistent] is a single-element list (or empty) containing the
 * `DamagedThisTurn` persistent annotation for this GSM's new victims; the store
 * merges it with any existing per-turn annotation rather than allocating a new
 * one. [clearDamagedThisTurn] signals that the store should delete the active
 * per-turn `DamagedThisTurn` at the start of the next turn's Upkeep.
 */
data class CombatAnnotationResult(
    val annotations: List<AnnotationInfo>,
    /**
     * Homogeneous noncombat damage owned by the frame's resolving spell or ability.
     * The annotation pipeline inserts this bundle inside that source's RS/RC bracket.
     * Mixed and ambiguous damage windows deliberately leave this empty.
     */
    val resolutionOwnedAnnotations: List<AnnotationInfo> = emptyList(),
    val hasCombatDamage: Boolean = false,
    val damageStep: Step = Step.CombatDamage_a2cb,
    val damagedThisTurnPersistent: List<AnnotationInfo> = emptyList(),
    val clearDamagedThisTurn: Boolean = false,
    /**
     * Frame indexes of the loyalty or defense counter losses that damage caused (CR 120.3c, CR 120.3h).
     * Their `CounterRemoved` rows are in [annotations], right after the damage, so the mechanic pass skips them.
     */
    val damageCounterLossEvents: Set<Int> = emptySet(),
    /** Life events consumed by the matching batch of hits, after life-loss replacements. */
    val damageLifeEvents: Map<Int, SeatId> = emptyMap(),
    /** The ID each source had at its last hit, kept when that source leaves in the same frame. */
    val hitSources: Map<ForgeCardId, InstanceId> = emptyMap(),
)

/**
 * Stage 3 of the annotation pipeline: generate combat damage annotations.
 *
 * Pure functions — no shared mutable state.
 */
@Suppress("MemberNameEqualsClassName")
object CombatAnnotations {
    /**
     * Generate combat damage annotations from events.
     *
     * Uses [GameEvent.DamageDealtToCard] and [GameEvent.DamageDealtToPlayer] events
     * captured synchronously on the engine thread (before Forge clears combat state).
     * The combat object's attackers list is empty by the time we build the GSM,
     * so we cannot query it here.
     *
     * Also reads the [GameEvent.CountersChanged] loyalty or defense decreases that Forge fires just
     * before the matching damage event.
     *
     * Annotation ordering matches expected protocol shape: PhaseOrStepModified → DamageDealt(s), each
     * followed by the CounterRemoved for the loyalty or defense loss it caused (CR 120.3c, CR 120.3h)
     * → SyntheticEvent → ModifiedLife → (ObjectIdChanged/ZoneTransfer handled by Stage 1).
     *
     * Takes frame values and an identity resolver for independent testability.
     *
     * [idResolver] finds the wire identity after the number of zone moves preceding each hit.
     */
    @Suppress("ElseCaseInsteadOfExhaustiveWhen") // Only damage events and the counter losses they cause contribute rows.
    internal fun combatAnnotations(
        events: List<GameEvent>,
        idResolver: (ForgeCardId, Int?) -> InstanceId,
    ): CombatAnnotationResult {
        val cardDamage = events.filterIsInstance<GameEvent.DamageDealtToCard>()
        val playerDamage = events.filterIsInstance<GameEvent.DamageDealtToPlayer>()
        val clearOnUpkeep =
            events.any { ev ->
                ev is GameEvent.PhaseChanged && ev.step == Step.Upkeep_a2cb.number
            }
        if (cardDamage.isEmpty() && playerDamage.isEmpty()) {
            return CombatAnnotationResult(
                annotations = emptyList(),
                clearDamagedThisTurn = clearOnUpkeep,
            )
        }

        val annotations = mutableListOf<AnnotationInfo>()

        // PhaseOrStepModified is now emitted from GameEvent.PhaseChanged in Stage 2b.
        // CombatDamage phase fires via GameEventTurnPhase before damage events.

        val victims = linkedSetOf<InstanceId>()
        val hitSources = mutableMapOf<ForgeCardId, InstanceId>()
        val firstLifeSource = mutableMapOf<SeatId, InstanceId>()
        val pendingHits = mutableSetOf<SeatId>()
        val losses = mutableMapOf<SeatId, Int>()
        val damageLifeEvents = mutableMapOf<Int, SeatId>()
        // Forge removes a planeswalker's loyalty or a battle's defense counters just before it reports the damage.
        val pendingCounterLoss = mutableMapOf<ForgeCardId, IndexedValue<GameEvent.CountersChanged>>()
        val counterLossEvents = mutableSetOf<Int>()
        for ((index, event) in events.withIndex()) {
            when (event) {
                is GameEvent.CountersChanged -> {
                    if (event.newCount < event.oldCount && CounterTypes.counterTypeId(event.counterType) in DAMAGE_COUNTER_TYPES) {
                        pendingCounterLoss[event.cardId] = IndexedValue(index, event)
                    }
                }
                is GameEvent.DamageDealtToCard -> {
                    val source = idResolver(event.sourceCardId, event.precedingZoneMoves)
                    hitSources[event.sourceCardId] = source
                    val target = idResolver(event.targetCardId, event.precedingZoneMoves)
                    annotations.add(AnnotationBuilder.damageDealt(source, target.toWireId(), event.amount, event.sourceKind))
                    victims.add(target)
                    pendingCounterLoss.remove(event.targetCardId)?.let { (index, loss) ->
                        // Named before any move this damage causes, like the DamageDealt row.
                        val counterType = CounterTypes.counterTypeId(loss.counterType)
                        annotations.add(AnnotationBuilder.counterRemoved(target, counterType, loss.oldCount - loss.newCount, source))
                        counterLossEvents.add(index)
                    }
                }
                is GameEvent.DamageDealtToPlayer -> {
                    val source = idResolver(event.sourceCardId, event.precedingZoneMoves)
                    hitSources[event.sourceCardId] = source
                    annotations.add(AnnotationBuilder.damageDealt(source, event.targetSeatId.toWireId(), event.amount, event.sourceKind))
                    if (event.changesLife && event.amount > 0) {
                        firstLifeSource.putIfAbsent(event.targetSeatId, source)
                        pendingHits.add(event.targetSeatId)
                    }
                }
                is GameEvent.LifeChanged -> {
                    // Forge processes simultaneous hits once per player. A replacement can change
                    // the amount lost without changing the damage dealt (Bloodletter of Aclazotz).
                    // A pain land's hit lands while the spell's cost is still open, so paidFor does not exclude it.
                    if (event.newLife < event.oldLife && pendingHits.remove(event.seatId)) {
                        losses.merge(event.seatId, event.newLife - event.oldLife, Int::plus)
                        damageLifeEvents[index] = event.seatId
                    }
                }
                else -> Unit
            }
        }

        appendPlayerLosses(annotations, playerDamage, firstLifeSource, losses)

        val damagedThisTurnPersistent =
            if (victims.isNotEmpty()) {
                listOf(AnnotationBuilder.damagedThisTurn(affectedIds = victims.toList()))
            } else {
                emptyList()
            }

        val damageFacts = events.mapNotNull { it.combatDamageFact() }
        return CombatAnnotationResult(
            annotations = annotations,
            resolutionOwnedAnnotations = annotations.takeIf { damageFacts.isNotEmpty() && damageFacts.none { it } }.orEmpty(),
            hasCombatDamage = damageFacts.isNotEmpty() && damageFacts.all { it },
            damageStep = events.combatDamageStep(),
            damagedThisTurnPersistent = damagedThisTurnPersistent,
            clearDamagedThisTurn = clearOnUpkeep,
            damageCounterLossEvents = counterLossEvents,
            damageLifeEvents = damageLifeEvents,
            hitSources = hitSources,
        )
    }

    private fun appendPlayerLosses(
        annotations: MutableList<AnnotationInfo>,
        playerDamage: List<GameEvent.DamageDealtToPlayer>,
        firstLifeSource: Map<SeatId, InstanceId>,
        losses: Map<SeatId, Int>,
    ) {
        // protocol: ModifiedLife.affector
        for ((seat, hits) in playerDamage.groupBy { it.targetSeatId }) {
            val source = firstLifeSource[seat] ?: continue
            val delta = losses[seat] ?: -hits.filter { it.changesLife }.sumOf { it.amount }
            annotations.add(AnnotationBuilder.syntheticEvent(source, seat))
            annotations.add(AnnotationBuilder.modifiedLife(seat, delta, affectorId = source))
        }
    }

    private val DAMAGE_COUNTER_TYPES = setOf(CounterType.Loyalty_a40e.number, CounterType.Defense.number)

    private fun List<GameEvent>.combatDamageStep(): Step {
        var currentDamageStep = Step.CombatDamage_a2cb
        for (event in this) {
            if (event is GameEvent.PhaseChanged) {
                if (event.step == Step.FirstStrikeDamage_a2cb.number) currentDamageStep = Step.FirstStrikeDamage_a2cb
                if (event.step == Step.CombatDamage_a2cb.number) currentDamageStep = Step.CombatDamage_a2cb
            }
            if (event.combatDamageFact() == true) {
                return currentDamageStep
            }
        }
        return Step.CombatDamage_a2cb
    }
}

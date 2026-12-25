package leyline.game.timer

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.types.SeatId
import leyline.game.annotations.AnnotationBuilder
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.AttackState
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.KeyValuePairInfo
import wotc.mtgo.gre.external.messaging.Messages.KeyValuePairValueType
import wotc.mtgo.gre.external.messaging.Messages.Phase
import wotc.mtgo.gre.external.messaging.Messages.Step
import wotc.mtgo.gre.external.messaging.Messages.TimerType
import wotc.mtgo.gre.external.messaging.Messages.TurnInfo

/** Turn 1 belongs to seat 1, and seat 2 has already used 20 seconds of its clock. */
private class Turns {
    private val time = TurnTime()
    private var states = 0
    var clocks = listOf(SeatClock.turnClocks(1), SeatClock.turnClocks(2))

    init {
        state(1, Phase.Main1_a549)
        clocks = clocks.map { it.requested(0, time.clockOf(it.seat)).withdrawn(22_000) }
    }

    fun state(
        turn: Int,
        phase: Phase,
        step: Step = Step.None_a2cb,
        vararg annotations: AnnotationInfo,
        attacking: Boolean = false,
    ) {
        val state =
            GameStateMessage
                .newBuilder()
                .setGameStateId(++states)
                .setTurnInfo(
                    TurnInfo
                        .newBuilder()
                        .setTurnNumber(turn)
                        .setActivePlayer(2 - turn % 2)
                        .setPhase(phase)
                        .setStep(step),
                ).addAllAnnotations(annotations.toList())
                .apply { if (attacking) addGameObjects(GameObjectInfo.newBuilder().setAttackState(AttackState.Attacking)) }
                .build()
        // Both viewers receive a copy of the same state.
        repeat(2) { clocks = time.after(listOf(state, state), clocks, NOW) }
    }

    fun attack(
        able: Int,
        opposing: Int,
    ) {
        clocks = listOf(time.attack(clocks[0], able, opposing), clocks[1])
    }

    fun block(
        able: Int,
        attackers: Int,
    ) {
        clocks = listOf(clocks[0], time.block(clocks[1], able, attackers))
    }

    fun timer(
        seat: Int,
        type: TimerType,
    ) = clocks[seat - 1].timers.single { it.type == type }

    /** Seconds added so far to the clocks of the active and of the other player. */
    fun added() =
        timer(1, TimerType.ActivePlayer).let { it.durationSec - 61 } to timer(2, TimerType.NonActivePlayer).let { it.durationSec - 45 }

    private companion object {
        const val NOW = 30_000L
    }
}

private fun action(
    seat: Int,
    type: ActionType,
    card: Int = 100,
) = AnnotationInfo
    .newBuilder()
    .addType(AnnotationType.UserActionTaken)
    .setAffectorId(seat)
    .addAffectedIds(card)
    .addDetails(
        KeyValuePairInfo
            .newBuilder()
            .setKey("actionType")
            .setType(KeyValuePairValueType.Int32)
            .addValueInt32(type.number),
    ).build()

class TurnTimeTest :
    FunSpec({
        tags(UnitTag)

        test("each step of combat and the second main phase add their time once") {
            val turns = Turns()
            val damage = AnnotationInfo.newBuilder().addType(AnnotationType.DamageDealt_af5a).build()
            val seen = mutableListOf(turns.added())

            fun after(change: Turns.() -> Unit) {
                turns.change()
                seen += turns.added()
            }
            after { state(1, Phase.Combat_a549, Step.BeginCombat_a2cb) }
            after { state(1, Phase.Combat_a549, Step.DeclareAttack_a2cb) }
            after { attack(able = 3, opposing = 2) }
            after { attack(able = 3, opposing = 2) }
            after { state(1, Phase.Combat_a549, Step.DeclareBlock_a2cb, attacking = true) }
            after { block(able = 4, attackers = 2) }
            after { block(able = 4, attackers = 2) }
            after { state(1, Phase.Combat_a549, Step.FirstStrikeDamage_a2cb, damage) }
            after { state(1, Phase.Combat_a549, Step.CombatDamage_a2cb) }
            after { state(1, Phase.Main2_a549) }
            after { state(1, Phase.Main2_a549) }
            seen shouldBe
                listOf(
                    0 to 0,
                    0 to 15,
                    0 to 15,
                    24 to 15,
                    24 to 15,
                    39 to 25,
                    39 to 31,
                    39 to 31,
                    // Seat 2 has used 20 and was given 31, so there is nothing to refill.
                    46 to 31,
                    53 to 31,
                    53 to 46,
                    53 to 46,
                )
        }

        test("a step that no state stops at still adds its time") {
            val turns = Turns()
            turns.state(
                1,
                Phase.Main2_a549,
                Step.None_a2cb,
                AnnotationBuilder.phaseOrStepModified(
                    SeatId(1),
                    Phase.Combat_a549.number,
                    Step.BeginCombat_a2cb.number,
                ),
                AnnotationBuilder.phaseOrStepModified(SeatId(1), Phase.Main2_a549.number, Step.None_a2cb.number),
            )
            turns.added() shouldBe (0 to 30)
        }

        test("the steps Forge passes over in combat add nothing") {
            val turns = Turns()
            val steps = listOf(Step.DeclareBlock_a2cb, Step.FirstStrikeDamage_a2cb, Step.CombatDamage_a2cb, Step.EndCombat_a2cb)
            for (step in steps) turns.state(1, Phase.Combat_a549, step)
            turns.added() shouldBe (0 to 0)
            turns.state(1, Phase.Combat_a549, Step.DeclareAttack_a2cb, attacking = true)
            turns.state(1, Phase.Combat_a549, Step.FirstStrikeDamage_a2cb)
            turns.added() shouldBe (0 to 0)
        }

        test("nobody able to attack or block adds nothing for them") {
            val turns = Turns()
            turns.state(1, Phase.Combat_a549, Step.DeclareAttack_a2cb)
            turns.attack(able = 0, opposing = 2)
            turns.state(1, Phase.Combat_a549, Step.DeclareBlock_a2cb, attacking = true)
            turns.block(able = 0, attackers = 2)
            turns.added() shouldBe (15 to 10)
        }

        test("a completed action adds 7 seconds to its player's clock, and a mana ability or a pass none") {
            for ((type, seconds) in listOf(
                ActionType.Play_add3 to 7,
                ActionType.Cast to 7,
                ActionType.Activate_add3 to 7,
                ActionType.ActivateMana to 0,
            )) {
                val turns = Turns()
                withClue(type) {
                    turns.state(1, Phase.Main1_a549, Step.None_a2cb, action(1, type))
                    turns.added() shouldBe (seconds to 0)
                    turns.state(1, Phase.Main1_a549, Step.None_a2cb, action(2, type))
                    turns.added() shouldBe (seconds to seconds)
                }
            }
        }

        test("refills never lift the other player above 45 seconds left") {
            val turns = Turns()
            repeat(4) { turns.state(1, Phase.Main1_a549, Step.None_a2cb, action(2, ActionType.Cast, card = it)) }
            turns.added() shouldBe (0 to 20)
        }

        test("a new turn returns both players' turn clocks to the start and swaps them") {
            val turns = Turns()
            turns.state(1, Phase.Main1_a549, Step.None_a2cb, action(1, ActionType.Cast), action(2, ActionType.Cast))
            turns.state(2, Phase.Beginning_a549, Step.Upkeep_a2cb)
            assertSoftly {
                // protocol: Timers.turn-reset
                for (seat in 1..2) {
                    for (type in listOf(TimerType.ActivePlayer, TimerType.NonActivePlayer)) {
                        turns.timer(seat, type).let { it.durationSec - it.baseSec to it.usedMs } shouldBe (0 to 0L)
                    }
                }
                turns.state(2, Phase.Main1_a549, Step.None_a2cb, action(2, ActionType.Cast))
                turns.timer(2, TimerType.ActivePlayer).durationSec shouldBe 68
            }
        }
    })

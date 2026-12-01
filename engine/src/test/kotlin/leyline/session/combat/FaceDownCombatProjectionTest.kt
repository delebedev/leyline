package leyline.session.combat

import forge.game.zone.ZoneType
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest

private data class FaceDownAttacker(
    val tag: String,
    val battlefield: String,
    val hand: String = "",
    val library: String = "Island;Island;Island",
)

private val ATTACKERS =
    listOf(
        FaceDownAttacker("face-down land", "Plains|FaceDown;Swamp"),
        FaceDownAttacker("face-down creature card", "Grey Host Reinforcements|FaceDown;Swamp"),
        FaceDownAttacker(
            "cloaked creature card",
            "Island;Island;Island;Swamp",
            hand = "Cryptic Coat",
            library = "Grey Host Reinforcements;Island;Island;Island;Island",
        ),
    )

/** The number of projections of [iid] after [snapshot], and those that drop the face-down overlay. */
private fun MatchFlowHarness.faceUpProjectionsSince(
    snapshot: Int,
    iid: Int,
): Pair<Int, List<String>> {
    val objects =
        gameStateMessagesSince(snapshot).flatMap { gsm ->
            gsm.gameObjectsList.filter { it.instanceId == iid }.map { gsm.gameStateId to it }
        }
    return objects.size to
        objects
            .filterNot { (_, obj) -> obj.isFacedown && obj.overlayGrpId == 3 }
            .map { (gs, obj) -> "gs$gs grpId=${obj.grpId} overlay=${obj.overlayGrpId} types=${obj.cardTypesList}" }
}

/**
 * A face-down creature stays face down in every state its controller receives while it is
 * declared as an attacker or blocker (protocol: FaceDown.self-envelope): the declaration
 * must not publish its printed name, types or abilities.
 */
class FaceDownCombatProjectionTest :
    SessionTest({
        for (case in ATTACKERS) {
            session(
                "${case.tag} stays face down while it is declared as an attacker",
                turns = 4,
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=${case.hand}
                    humanbattlefield=${case.battlefield}
                    humanlibrary=${case.library}
                    ailibrary=Forest;Forest;Forest;Forest
                    """.trimIndent(),
            ) {
                if (case.hand.isNotEmpty()) {
                    castSpellByName("Cryptic Coat") shouldBe true
                    passUntil(maxPasses = 10) {
                        human.getZone(ZoneType.Battlefield).cards.any { it.isCloaked }
                    } shouldBe true
                    passUntilTurn(3, maxPasses = 60)
                    advanceToMain1()
                }
                val card = human.getZone(ZoneType.Battlefield).cards.single { it.isFaceDown }
                val iid = bridge.instanceId(card)
                val snap = messageSnapshot()

                advanceToCombat()
                declareAttackers(listOf(iid))

                val (seen, faceUp) = faceUpProjectionsSince(snap, iid)
                withClue("Forge keeps the attacker face down") { card.isFaceDown shouldBe true }
                withClue("the attacker is republished while combat is declared") { seen shouldBeGreaterThan 0 }
                withClue("projections that reveal the face-down attacker") { faceUp.shouldBeEmpty() }
            }
        }

        session(
            "face-down creature card stays face down while it is declared as a blocker",
            aiScript = listOf(ScriptedAction.Attack(listOf("Centaur Courser")), ScriptedAction.PassPriority),
            puzzle =
                """
                ActivePlayer=AI
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Grey Host Reinforcements|FaceDown;Swamp
                humanlibrary=Island;Island;Island
                aibattlefield=Centaur Courser
                ailibrary=Forest;Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val card = human.getZone(ZoneType.Battlefield).cards.single { it.isFaceDown }
            val iid = bridge.instanceId(card)
            val snap = messageSnapshot()
            passUntil(maxPasses = 6) { allMessages.any { it.hasDeclareBlockersReq() } } shouldBe true
            val attackerIid =
                allMessages
                    .last { it.hasDeclareBlockersReq() }
                    .declareBlockersReq.blockersList
                    .single { it.blockerInstanceId == iid }
                    .attackerInstanceIdsList
                    .single()

            declareBlockers(mapOf(iid to attackerIid))

            val (seen, faceUp) = faceUpProjectionsSince(snap, iid)
            withClue("Forge keeps the blocker face down") { card.isFaceDown shouldBe true }
            withClue("the blocker is republished while combat is declared") { seen shouldBeGreaterThan 0 }
            withClue("projections that reveal the face-down blocker") { faceUp.shouldBeEmpty() }
        }
    })

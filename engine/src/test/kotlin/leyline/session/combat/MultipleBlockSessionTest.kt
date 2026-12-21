package leyline.session.combat

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest

// Steps of one declaration: each check gates the next step.
@Suppress("MissingAssertSoftly")
class MultipleBlockSessionTest :
    SessionTest({
        fun board(
            blocker: String,
            attackers: String = "Grizzly Bears;Runeclaw Bear;Centaur Courser",
        ) = """
            ActivePlayer=AI
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=$blocker
            humanlibrary=Forest;Forest;Forest;Forest;Forest
            aibattlefield=$attackers
            ailibrary=Island;Island;Island;Island;Island
            """.trimIndent()

        val attack = listOf(ScriptedAction.Attack(listOf("Grizzly Bears", "Runeclaw Bear", "Centaur Courser")), ScriptedAction.PassPriority)

        fun leyline.tooling.headless.MatchFlowHarness.row(blocker: Int) =
            allMessages
                .last { it.hasDeclareBlockersReq() }
                .declareBlockersReq.blockersList
                .single { it.blockerInstanceId == blocker }

        session("a creature that blocks any number of creatures blocks two attackers", puzzle = board("Wall of Glare"), aiScript = attack) {
            passUntil(maxPasses = 40) { allMessages.any { it.hasDeclareBlockersReq() } }.shouldBeTrue()
            val wall = humanBattlefieldCreatures().single().first
            val bears = ai.battlefield.iid("Grizzly Bears")
            val runeclaw = ai.battlefield.iid("Runeclaw Bear")
            row(wall).maxAttackers shouldBe 3

            toggleBlockers(mapOf(wall to bears))
            assertSoftly(row(wall)) {
                selectedAttackerInstanceIdsList shouldBe listOf(bears)
                attackerInstanceIdsList shouldContainExactlyInAnyOrder listOf(runeclaw, ai.battlefield.iid("Centaur Courser"))
            }
            toggleBlockers(mapOf(wall to runeclaw))
            row(wall).selectedAttackerInstanceIdsList shouldContainExactlyInAnyOrder listOf(bears, runeclaw)

            submitBlockers()
            // Both bears are blocked: only the unblocked Centaur Courser deals damage. The 0-power
            // wall has no damage to divide, so no damage prompt holds the game.
            passUntil(maxPasses = 40) { human.life < 20 }.shouldBeTrue()
            human.life shouldBe 17
        }

        session(
            "a creature that blocks an additional creature blocks two attackers, not three",
            puzzle = board("Night Market Guard"),
            aiScript = attack,
        ) {
            passUntil(maxPasses = 40) { allMessages.any { it.hasDeclareBlockersReq() } }.shouldBeTrue()
            val guard = humanBattlefieldCreatures().single().first
            val bears = ai.battlefield.iid("Grizzly Bears")
            val runeclaw = ai.battlefield.iid("Runeclaw Bear")
            row(guard).maxAttackers shouldBe 2

            toggleBlockers(mapOf(guard to bears))
            toggleBlockers(mapOf(guard to runeclaw))
            assertSoftly(row(guard)) {
                selectedAttackerInstanceIdsList shouldContainExactlyInAnyOrder listOf(bears, runeclaw)
                attackerInstanceIdsCount shouldBe 0
            }
            submitBlockers()
            val blocked = bridge.getGame()!!.combat.getAttackersBlockedBy(human.battlefield.card("Night Market Guard"))
            blocked.map { it.name } shouldContainExactlyInAnyOrder listOf("Grizzly Bears", "Runeclaw Bear")

            // The blocker divides its 3 damage between the two attackers it blocks.
            passUntil(maxPasses = 40) { pendingPrompt()?.hasAssignDamageReq() == true }.shouldBeTrue()
            pendingPrompt()!!.assignDamageReq.damageAssignersList.map { it.instanceId } shouldBe listOf(guard)
            assignDamage(listOf(guard to listOf(bears to 2, runeclaw to 1)))
            passUntil(maxPasses = 40) { human.life < 20 }.shouldBeTrue()
            assertSoftly {
                ai.getZone(ZoneType.Graveyard).cards.map { it.name } shouldBe listOf("Grizzly Bears")
                human.life shouldBe 17
            }
        }

        session(
            "a blocker takes a Lure attacker and another one in either order",
            puzzle = board("Wall of Glare", "Grizzly Bears|Id:301;Lure|Id:302|AttachedTo:301;Runeclaw Bear"),
            aiScript = listOf(ScriptedAction.Attack(listOf("Grizzly Bears", "Runeclaw Bear")), ScriptedAction.PassPriority),
        ) {
            passUntil(maxPasses = 40) { allMessages.any { it.hasDeclareBlockersReq() } }.shouldBeTrue()
            val wall = humanBattlefieldCreatures().single().first
            // The attacker without Lure first: Forge accepts it only once the wall blocks the Lure attacker.
            toggleBlockers(mapOf(wall to ai.battlefield.iid("Runeclaw Bear")))
            toggleBlockers(mapOf(wall to ai.battlefield.iid("Grizzly Bears")))
            val requests = allMessages.size
            submitBlockers()
            // The 0-power wall leaves nothing to stop on, so the game runs past combat: read the
            // declared blocks from the state sent after the submit, then the life after damage.
            val blocks =
                allMessages
                    .drop(requests)
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.gameObjectsList }
                    .filter { it.instanceId == wall && it.hasBlockInfo() }
                    .map { it.blockInfo.attackerIdsList.toSet() }
            passUntil(maxPasses = 40) { bridge.getGame()!!.isGameOver || bridge.getGame()!!.phaseHandler.turn > 1 }.shouldBeTrue()
            assertSoftly {
                allMessages.drop(requests).none { it.hasDeclareBlockersReq() }.shouldBeTrue()
                blocks shouldContain setOf(ai.battlefield.iid("Grizzly Bears"), ai.battlefield.iid("Runeclaw Bear"))
                human.life shouldBe 20
            }
        }
    })

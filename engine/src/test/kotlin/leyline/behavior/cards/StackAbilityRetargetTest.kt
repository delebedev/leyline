package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.*
import forge.game.zone.ZoneType as ForgeZoneType

/**
 * Choosing new targets for an ability already on the stack re-targets that stack
 * object; the game continues and the ability resolves on its new target.
 */
class StackAbilityRetargetTest :
    SessionTest({
        fun puzzle(
            humanBattlefield: String,
            humanHand: String = "Deflecting Swat",
            aiBattlefield: String = "Grizzly Bears;Runeclaw Bear",
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=$humanHand
            humanbattlefield=$humanBattlefield;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain
            humanlibrary=Mountain
            aibattlefield=$aiBattlefield
            ailibrary=Forest
            """

        fun lastStackAbilityIid(messages: List<GREToClientMessage>): Int =
            messages
                .last { msg ->
                    msg.hasGameStateMessage() &&
                        msg.gameStateMessage.gameObjectsList.any { it.type == GameObjectType.Ability }
                }.gameStateMessage.gameObjectsList
                .last { it.type == GameObjectType.Ability }
                .instanceId

        /**
         * Cast Deflecting Swat on [abilityIid], accept its change and move the ability to
         * [newTargetIid]. The target request names the ability already on the stack as its
         * source, and no other ability object appears while its new targets are chosen.
         */
        fun MatchFlowHarness.retarget(
            abilityIid: Int,
            newTargetIid: Int,
            assertRetarget: () -> Unit = {},
        ) {
            val swatStart = messageSnapshot()
            castSpellByName("Deflecting Swat").shouldBeTrue()
            passUntil(maxPasses = 5) { messagesSince(swatStart).any { it.hasSelectTargetsReq() } }.shouldBeTrue()
            selectTargets(listOf(abilityIid))

            val confirmStart = messageSnapshot()
            passUntil(maxPasses = 10) {
                messagesSince(confirmStart).any { it.type == GREMessageType.OptionalActionMessage_695e }
            }.shouldBeTrue()
            val retargetStart = messageSnapshot()
            respondToOptionalAction(accept = true)
            passUntil(maxPasses = 5) { messagesSince(retargetStart).any { it.hasSelectTargetsReq() } }.shouldBeTrue()
            messagesSince(retargetStart).first { it.hasSelectTargetsReq() }.selectTargetsReq.sourceId shouldBe abilityIid
            selectTargets(listOf(newTargetIid))
            messagesSince(retargetStart)
                .filter { it.hasGameStateMessage() }
                .flatMap { it.gameStateMessage.gameObjectsList }
                .filter { it.type == GameObjectType.Ability && it.instanceId != abilityIid }
                .map { it.instanceId }
                .shouldBeEmpty()
            assertRetarget()
            passUntil(maxPasses = 10) { game().stack.isEmpty }.shouldBeTrue()
        }

        session(
            "an activated ability whose source left the battlefield takes new targets",
            puzzle = puzzle("Mogg Fanatic"),
            fullControl = true,
        ) {
            val bears = ai.battlefield.card("Grizzly Bears")
            val runeclaw = ai.battlefield.card("Runeclaw Bear")
            val runeclawIid = ai.battlefield.iid("Runeclaw Bear")

            activateAbility("Mogg Fanatic").shouldBeTrue()
            passUntil(maxPasses = 5) { allMessages.lastOrNull()?.hasSelectTargetsReq() == true }.shouldBeTrue()
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            val abilityIid = lastStackAbilityIid(allMessages)

            retarget(abilityIid, runeclawIid)

            assertSoftly {
                game().isGameOver shouldBe false
                bears.damage shouldBe 0
                runeclaw.damage shouldBe 1
            }
        }

        session(
            "a triggered ability takes new targets",
            puzzle = puzzle("Mountain", humanHand = "Flametongue Kavu;Deflecting Swat"),
            fullControl = true,
        ) {
            val bears = ai.battlefield.card("Grizzly Bears")
            val runeclaw = ai.battlefield.card("Runeclaw Bear")
            val runeclawIid = ai.battlefield.iid("Runeclaw Bear")

            val kavuStart = messageSnapshot()
            castSpellByName("Flametongue Kavu").shouldBeTrue()
            passUntil(maxPasses = 10) { messagesSince(kavuStart).any { it.hasSelectTargetsReq() } }.shouldBeTrue()
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            val abilityIid = lastStackAbilityIid(allMessages)

            retarget(abilityIid, runeclawIid)

            assertSoftly {
                game().isGameOver shouldBe false
                ai.battlefield.card("Grizzly Bears") shouldBe bears
                ai.graveyard.card("Runeclaw Bear") shouldBe runeclaw
            }
        }

        session(
            "a triggered ability updates its existing target row when pointed at another spell",
            puzzle =
                puzzle(
                    humanBattlefield = "Forest;Island;Island",
                    humanHand = "Shock;Lightning Bolt;Mystic Snake;Deflecting Swat",
                ),
            fullControl = true,
        ) {
            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))
            val shock = bridge.instanceId(game().stack.first().sourceCard)
            castSpellByName("Lightning Bolt").shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))
            val bolt = bridge.instanceId(game().stack.first().sourceCard)

            val snakeStart = messageSnapshot()
            castSpellByName("Mystic Snake").shouldBeTrue()
            passUntil(maxPasses = 10) { messagesSince(snakeStart).any { it.hasSelectTargetsReq() } }.shouldBeTrue()
            selectTargets(listOf(shock))
            val trigger = lastStackAbilityIid(allMessages)

            fun target() = allMessages.persistentAnnotationsOfType(AnnotationType.TargetSpec).last { it.affectorId == trigger }
            val original = target()
            original.affectedIdsList shouldBe listOf(shock)
            retarget(trigger, bolt) {
                val moved = target()
                moved.id shouldBe original.id
                moved.affectedIdsList shouldBe listOf(bolt)
            }
            ai.life shouldBe 18
        }

        session(
            "a loyalty ability whose transformed source died paying its cost takes new targets",
            puzzle =
                puzzle(
                    "Grist, Voracious Larva|Transformed|Counters:LOYALTY=2",
                    aiBattlefield = "Sol Ring;Mind Stone",
                ),
            fullControl = true,
        ) {
            val solRing = ai.battlefield.card("Sol Ring")
            val mindStoneIid = ai.battlefield.iid("Mind Stone")

            activateAbility("Grist, the Plague Swarm", abilityIndex = 1).shouldBeTrue()
            passUntil(maxPasses = 5) { allMessages.lastOrNull()?.hasSelectTargetsReq() == true }.shouldBeTrue()
            selectTargets(listOf(ai.battlefield.iid("Sol Ring")))
            human.graveyard.card("Grist, Voracious Larva")
            val abilityIid = lastStackAbilityIid(allMessages)

            retarget(abilityIid, mindStoneIid)

            assertSoftly {
                game().isGameOver shouldBe false
                solRing.zone.zoneType shouldBe ForgeZoneType.Battlefield
                ai.graveyard.card("Mind Stone")
            }
        }
    })

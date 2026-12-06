package leyline.match

import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.copilot.CopilotProposalService
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.BlockWarningType
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.FailureReason
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType

/**
 * Two-phase combat under the response-envelope contract (ResponseEnvelopeGuard). Contract: the
 * DeclareAttackersResp answers the first DeclareAttackersReq and the
 * SubmitAttackersReq answers the re-prompt the host emits after the selection —
 * each echoing that prompt's msgId in respId. The host validates the correlation
 * and rejects a mismatch with an IllegalRequest (ReqRespMismatch).
 *
 * Proves the two-round-trip end to end: a correctly-sequenced attack confirms
 * (opponent takes damage, no IllegalRequest), and a submit carrying a stale
 * respId is rejected.
 */
@Suppress("MissingAssertSoftly")
class TwoPhaseCombatFidelityTest :
    SessionTest({
        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
            TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            TestCardRegistry.ensureCardRegistered("Air Elemental")
        }

        session(
            "invalid completed menace block retries without stale assignments",
            puzzleFile = "data/puzzles/menace-block-declaration.pzl",
        ) {
            passUntil(maxPasses = 40) { allMessages.any { it.hasDeclareBlockersReq() } }.shouldBeTrue()
            val prompt = allMessages.last { it.hasDeclareBlockersReq() }
            val corpse = humanBattlefieldCreatures().first { it.second == "Walking Corpse" }.first
            val bear = humanBattlefieldCreatures().first { it.second == "Grizzly Bears" }.first
            val attacker =
                prompt.declareBlockersReq.blockersList
                    .first()
                    .attackerInstanceIdsList
                    .first()
            prompt.declareBlockersReq.blockWarningsCount shouldBe 0
            toggleBlockers(mapOf(corpse to attacker))
            val warning =
                allMessages
                    .last { it.hasDeclareBlockersReq() }
                    .declareBlockersReq.blockWarningsList
                    .single()
            warning.instanceId shouldBe attacker
            warning.type shouldBe BlockWarningType.InsufficientBlockers
            warning.warningPromptId shouldBe 117
            val selectedPrompt = latestPromptMsgId()
            repeat(2) {
                submitBlockers()
                val retry = allMessages.last { it.hasDeclareBlockersReq() }
                retry.msgId shouldBeGreaterThan selectedPrompt
                retry.declareBlockersReq.blockWarningsCount shouldBe 0
                bridge
                    .getGame()!!
                    .combat.allBlockers.size shouldBe 0
                human.life shouldBe 7
                ai.life shouldBe 20
                bridge.getGame()!!.stack.size() shouldBe 0
                toggleBlockers(mapOf(corpse to attacker))
            }
            toggleBlockers(mapOf(bear to attacker))
            allMessages.last { it.hasDeclareBlockersReq() }.declareBlockersReq.blockWarningsCount shouldBe 0
            submitBlockers()
            bridge
                .getGame()!!
                .combat
                .getBlockers(
                    bridge
                        .getGame()!!
                        .combat.attackers
                        .first(),
                ).size shouldBe 2
            passUntil(maxPasses = 40) { ai.life == 27 }.shouldBeTrue()
            human.life shouldBe 7
            // protocol: ModifiedLife.affector
            // Lifelink damage to the blockers gains the attacker's controller life, named by the attacker.
            allMessages
                .filter { it.hasGameStateMessage() }
                .flatMap { it.gameStateMessage.annotationsList }
                .single { AnnotationType.ModifiedLife in it.typeList && it.affectedIdsList == listOf(2) }
                .affectorId shouldBe attacker
        }

        session(
            "illegal blocker pair rolls back legal prefix before fresh prompt",
            puzzle =
                """
                ActivePlayer=AI
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Walking Corpse;Grizzly Bears
                humanlibrary=Forest;Forest;Forest;Forest;Forest
                aibattlefield=Centaur Courser;Air Elemental
                ailibrary=Island;Island;Island;Island;Island
                """.trimIndent(),
            aiScript = listOf(ScriptedAction.Attack(listOf("Centaur Courser", "Air Elemental")), ScriptedAction.PassPriority),
        ) {
            passUntil(maxPasses = 40) { allMessages.any { it.hasDeclareBlockersReq() } }.shouldBeTrue()
            val corpse = humanBattlefieldCreatures().first { it.second == "Walking Corpse" }.first
            val bear = humanBattlefieldCreatures().first { it.second == "Grizzly Bears" }.first
            val combat = bridge.getGame()!!.combat
            val courser = bridge.getOrAllocInstanceId(ForgeCardId(combat.attackers.first { it.name == "Centaur Courser" }.id)).value
            val elemental = bridge.getOrAllocInstanceId(ForgeCardId(combat.attackers.first { it.name == "Air Elemental" }.id)).value
            val offered = allMessages.last { it.hasDeclareBlockersReq() }.declareBlockersReq
            offered.blockersList
                .first { it.blockerInstanceId == bear }
                .attackerInstanceIdsList shouldNotContain elemental
            toggleBlockers(linkedMapOf(corpse to courser, bear to elemental))
            val selectedPrompt = latestPromptMsgId()
            submitBlockers()
            val retry = allMessages.last { it.hasDeclareBlockersReq() }
            retry.msgId shouldBeGreaterThan selectedPrompt
            retry.declareBlockersReq.blockersList.sumOf { it.selectedAttackerInstanceIdsCount } shouldBe 0
            combat.allBlockers.size shouldBe 0
            bridge.getGame()!!.stack.size() shouldBe 0
            human.life shouldBe 20
            ai.life shouldBe 20
            declareBlockers(mapOf(corpse to courser, bear to courser))
            passUntil(maxPasses = 40) { human.life == 16 }.shouldBeTrue()
        }

        session(
            "attack confirms under fidelity mode — opponent takes damage, no IllegalRequest",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                removesummoningsickness=true

                humanbattlefield=Grizzly Bears
                humanlibrary=Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            turns = 5,
        ) {
            passUntil(maxPasses = 30) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
            val bearIid = humanBattlefieldCreatures().first { it.second == "Grizzly Bears" }.first

            // Two-round-trip: declareAttackers sends the selection, then the
            // submit — submitWithGsId stamps each with the pending prompt's
            // msgId, which advances via the host's echo-back between them.
            declareAttackers(listOf(bearIid))
            passUntil(maxPasses = 30) { ai.life < 20 }.shouldBeTrue()

            // Attack resolved: opponent below starting life, and the host never
            // rejected the submit.
            ai.life shouldBeLessThan 20
            allMessages.count { it.type == GREMessageType.IllegalRequest } shouldBe 0
        }

        session(
            "consult-driven attack walks the two-round-trip to completion under fidelity mode",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                removesummoningsickness=true

                humanbattlefield=Grizzly Bears
                humanlibrary=Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            turns = 5,
        ) {
            passUntil(maxPasses = 30) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()

            fun decodeSingle(hex: String): ClientToGREMessage {
                val bytes = ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
                return ClientToGREMessage.parseFrom(bytes)
            }

            // Drive declaration purely off consult proposals: each round reads
            // the latest (re-)prompt, injects the proposed bytes verbatim, and
            // stops once the proposal is the Submit. Fidelity mode rejects any
            // envelope the consult stamps wrong, so a mismatch fails the walk.
            val service = CopilotProposalService(bridge, SeatId(1))
            var rounds = 0
            while (rounds++ < 5) {
                drainSink()
                val prompt = allMessages.last { it.hasDeclareAttackersReq() }
                val hex = service.propose(prompt).responses.single()
                val msg = decodeSingle(hex)
                msg.respId shouldBe prompt.msgId
                send(msg)
                if (msg.type == ClientMessageType.SubmitAttackersReq) break
            }

            passUntil(maxPasses = 30) { ai.life < 20 }.shouldBeTrue()
            ai.life shouldBeLessThan 20
            allMessages.count { it.type == GREMessageType.IllegalRequest } shouldBe 0
        }

        session(
            "submit with a stale respId is rejected (ReqRespMismatch)",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                removesummoningsickness=true

                humanbattlefield=Grizzly Bears
                humanlibrary=Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            turns = 5,
        ) {
            passUntil(maxPasses = 30) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
            // Deliberately submit with a wrong respId (1 — never a real prompt
            // msgId here). The host must reject it with an IllegalRequest.
            val staleSubmit =
                ClientToGREMessage
                    .newBuilder()
                    .setType(ClientMessageType.SubmitAttackersReq)
                    .setSystemSeatId(1)
                    .setRespId(1)
                    .setGameStateId(latestPromptGsId())
                    .build()
            val before = allMessages.size
            send(staleSubmit)
            drainSink()

            val illegal = allMessages.drop(before).filter { it.type == GREMessageType.IllegalRequest }
            illegal.size shouldBe 1
            illegal.single().illegalRequestMessage.reason shouldBe FailureReason.ReqRespMismatch
        }
    })

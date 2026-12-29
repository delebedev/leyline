package leyline.session.combat

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import leyline.bridge.types.SeatId
import leyline.copilot.AttackRecipient
import leyline.copilot.CopilotProposalService
import leyline.copilot.ForgeAiPolicy
import leyline.copilot.PromptDecisionAdvisor
import leyline.copilot.PromptDecisionResult
import leyline.copilot.SimDecision
import leyline.copilot.SuppliedDecision
import leyline.testkit.SessionTest
import leyline.testkit.playerDamageRecipient

class CopilotAttackRecipientTest :
    SessionTest({
        session(
            "a supplied pod attack needs a defender offered for that attacker",
            puzzleFile = "data/puzzles/commander-pod-combat.pzl",
            fullControl = true,
        ) {
            advanceToCombat()
            val prompt = allMessages.last { it.hasDeclareAttackersReq() }
            val lions = human.battlefield.iid("Savannah Lions")
            val service = CopilotProposalService(bridge, SeatId(1))
            val attack = SuppliedDecision("attack", targets = listOf(lions))
            val omitted = service.realize(prompt, attack)
            val chosen =
                Json.decodeFromString<SuppliedDecision>(
                    """{"intent":"attack","targets":[$lions],"attackRecipients":[{"attackerId":$lions,"recipientId":4}]}""",
                )
            val proposal = service.realize(prompt, chosen)
            assertSoftly {
                omitted.intent shouldBe "unrealizable"
                omitted.reason shouldBe "Attack needs an offered defender for $lions"
                proposal.intent shouldBe "attack"
                proposal.attackRecipients shouldBe chosen.attackRecipients
                proposal.responses.size shouldBe 1
            }
            val vanguard = human.battlefield.iid("Elite Vanguard")
            val both =
                chosen.copy(
                    targets = listOf(lions, vanguard),
                    attackRecipients = chosen.attackRecipients + AttackRecipient(vanguard, 3),
                )
            val first = service.realize(prompt, both)
            val partial = service.realize(prompt, both.copy(attackRecipients = chosen.attackRecipients))
            assertSoftly {
                first.combatPlan shouldBe mapOf(lions to 4, vanguard to 3)
                first.attackRecipients.size shouldBe 1
                first.decisionSource shouldBe null
                partial.attackRecipients shouldBe chosen.attackRecipients
                partial.combatPlan shouldBe null
            }
            listOf(
                listOf(AttackRecipient(lions, 1)),
                listOf(AttackRecipient(lions, 2), AttackRecipient(lions, 4)),
                listOf(AttackRecipient(lions, 4), AttackRecipient(vanguard, 3)),
            ).forEach { invalid ->
                service.realize(prompt, attack.copy(attackRecipients = invalid)).intent shouldBe "unrealizable"
            }
        }

        session(
            "a supplied attack cannot change an echoed defender before adding an attacker or submitting",
            puzzleFile = "data/puzzles/commander-pod-combat.pzl",
            fullControl = true,
        ) {
            advanceToCombat()
            val lions = human.battlefield.iid("Savannah Lions")
            val vanguard = human.battlefield.iid("Elite Vanguard")
            val request = allMessages.last { it.hasDeclareAttackersReq() }.declareAttackersReq
            val defender =
                request.attackersList
                    .first { it.attackerInstanceId == lions }
                    .legalDamageRecipientsList
                    .single { it.playerSystemSeatId == 2 }
            val echo =
                toggleAttackers(listOf(lions), damageRecipients = mapOf(lions to defender))
                    .last { it.hasDeclareAttackersReq() }
            echo.declareAttackersReq.attackersList
                .single { it.attackerInstanceId == lions }
                .selectedDamageRecipient shouldBe defender

            val service = CopilotProposalService(bridge, SeatId(1))
            val attack = SuppliedDecision("attack", targets = listOf(lions))
            val same = attack.copy(attackRecipients = listOf(AttackRecipient(lions, 2)))
            val changed = attack.copy(attackRecipients = listOf(AttackRecipient(lions, 4)))
            val split =
                changed.copy(
                    targets = listOf(lions, vanguard),
                    attackRecipients = changed.attackRecipients + AttackRecipient(vanguard, 3),
                )
            assertSoftly {
                val submit = service.realize(echo, attack)
                submit.intent shouldBe "submit_attackers"
                submit.combatPlan shouldBe mapOf(lions to 2)
                service.realize(echo, same).intent shouldBe "submit_attackers"
                for (plan in listOf(changed, split)) {
                    val refused = service.realize(echo, plan)
                    refused.intent shouldBe "unrealizable"
                    refused.responses shouldBe emptyList()
                }
            }
        }

        session(
            "Forge AI attacks the opposing planeswalker in a duel while an implicit supplied attack goes at the player",
            puzzleFile = "data/puzzles/planeswalker-combat-destroy.pzl",
            fullControl = true,
        ) {
            advanceToCombat()
            val prompt = allMessages.last { it.hasDeclareAttackersReq() }
            val goblin = human.battlefield.iid("Raging Goblin")
            val liliana = ai.battlefield.iid("Liliana of the Veil")
            val walker =
                prompt.declareAttackersReq.attackersList
                    .first { it.attackerInstanceId == goblin }
                    .legalDamageRecipientsList
                    .single { it.planeswalkerInstanceId == liliana }
            val advisor = PromptDecisionAdvisor(ForgeAiPolicy({ bridge }, SeatId(1)))
            val answer = advisor.decide(prompt) as PromptDecisionResult.Chosen
            answer.decision shouldBe SimDecision.DeclareAttackers(listOf(goblin), mapOf(goblin to walker))

            // Forge AI's own target is not one that meets the requirement, so the offered one replaces it.
            val request = prompt.declareAttackersReq
            val mustAttackPlayer =
                prompt
                    .toBuilder()
                    .setDeclareAttackersReq(
                        request.toBuilder().clearAttackers().addAllAttackers(
                            request.attackersList.map { row ->
                                if (row.attackerInstanceId != goblin) return@map row
                                row
                                    .toBuilder()
                                    .setMustAttack(true)
                                    .clearLegalDamageRecipients()
                                    .addLegalDamageRecipients(playerDamageRecipient(2))
                                    .build()
                            },
                        ),
                    ).build()
            (advisor.decide(mustAttackPlayer) as PromptDecisionResult.Chosen).decision shouldBe
                SimDecision.DeclareAttackers(listOf(goblin), mapOf(goblin to playerDamageRecipient(2)))

            val service = CopilotProposalService(bridge, SeatId(1))
            val attack = SuppliedDecision("attack", targets = listOf(goblin))
            val advised = service.propose(prompt)
            advised.decisionSource shouldBe "ForgeAi"
            advised.combatPlan shouldBe mapOf(goblin to liliana)
            val implicit =
                prompt
                    .toBuilder()
                    .setDeclareAttackersReq(
                        request.toBuilder().clearAttackers().clearQualifiedAttackers().addQualifiedAttackers(
                            request.qualifiedAttackersList
                                .first { it.attackerInstanceId == goblin }
                                .toBuilder()
                                .clearLegalDamageRecipients(),
                        ),
                    ).build()
            service.realize(implicit, attack).combatPlan shouldBe mapOf(goblin to null)
            val explicit = attack.copy(attackRecipients = listOf(AttackRecipient(goblin, liliana)))
            assertSoftly {
                service.realize(prompt, attack).attackRecipients shouldBe listOf(AttackRecipient(goblin, 2))
                service.realize(prompt, explicit).attackRecipients shouldBe explicit.attackRecipients
            }
        }
    })

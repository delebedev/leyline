package leyline.copilot

import forge.game.phase.PhaseType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.tooling.headless.ScriptedAction
import wotc.mtgo.gre.external.messaging.Messages.ActionType

class ModalCastingConsultTest :
    SessionTest({
        for ((target, otherTarget, preferredMode) in listOf(
            Triple("Goblin Piker", "Sol Ring", 0),
            Triple("Sol Ring", "Goblin Piker", 1),
        )) {
            session(
                "Abrade advice prefers mode $preferredMode against $target",
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Mountain;Mountain;$otherTarget
                    humanhand=Abrade
                    humanlibrary=Mountain;Mountain
                    aibattlefield=$target
                    ailibrary=Mountain;Mountain
                    """.trimIndent(),
                fullControl = true,
            ) {
                castSpellUntilCastingTimeOptionsReq("Abrade")
                val prompt = allMessages.last { it.hasCastingTimeOptionsReq() }
                val choice = prompt.castingTimeOptionsReq.castingTimeOptionReqList.single()
                val modes = choice.modalReq.modalOptionsList.map { it.grpId }
                val expectedModes =
                    bridge.cardRepository
                        .lookupModalOptions(choice.grpId)
                        .shouldNotBeNull()
                        .childGrpIds
                val live = consult("live", prompt)
                val rebuilt = consult("snapshot", prompt)
                assertSoftly {
                    modes shouldBe expectedModes
                    live.decisionSource shouldBe PromptDecisionSource.ForgeAi.name
                    live.modalGrpIds shouldBe listOf(expectedModes[preferredMode])
                    rebuilt.decisionSource shouldBe PromptDecisionSource.ForgeAi.name
                    rebuilt.modalGrpIds shouldBe live.modalGrpIds
                }
            }
        }

        session(
            "Izzet Charm advice matches offered modes after an earlier printed mode is excluded",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Island;Mountain
                humanhand=Izzet Charm
                humanlibrary=Mountain;Mountain
                aibattlefield=Dark Confidant
                ailibrary=Mountain;Mountain
                """.trimIndent(),
            fullControl = true,
        ) {
            castSpellUntilCastingTimeOptionsReq("Izzet Charm")
            val prompt = allMessages.last { it.hasCastingTimeOptionsReq() }
            val choice = prompt.castingTimeOptionsReq.castingTimeOptionReqList.single()
            val printed =
                bridge.cardRepository
                    .lookupModalOptions(choice.grpId)
                    .shouldNotBeNull()
                    .childGrpIds
            val live = consult("live", prompt)
            val rebuilt = consult("snapshot", prompt)
            assertSoftly {
                choice.modalReq.excludedOptionsList.map { it.grpId } shouldBe printed.take(1)
                choice.modalReq.modalOptionsList.map { it.grpId } shouldBe printed.drop(1)
                live.modalGrpIds shouldBe listOf(printed[1])
                rebuilt.decisionSource shouldBe PromptDecisionSource.ForgeAi.name
                rebuilt.modalGrpIds shouldBe live.modalGrpIds
            }
        }

        session(
            "advice keeps the opponent as caster when choosing a Fatal Lore mode",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Island
                humanlibrary=Island;Island;Island;Island
                aibattlefield=Swamp;Swamp;Swamp;Swamp
                aihand=Fatal Lore
                ailibrary=Swamp;Swamp;Swamp;Swamp
                """.trimIndent(),
            aiScript = listOf(ScriptedAction.CastSpell("Fatal Lore")),
            fullControl = true,
            turns = 3,
        ) {
            passUntil { allMessages.any { it.hasCastingTimeOptionsReq() } } shouldBe true
            val prompt = allMessages.last { it.hasCastingTimeOptionsReq() }
            val choice = prompt.castingTimeOptionsReq.castingTimeOptionReqList.single()
            val printed =
                bridge.cardRepository
                    .lookupModalOptions(choice.grpId)
                    .shouldNotBeNull()
                    .childGrpIds
            val live = consult("live", prompt)
            val rebuilt = consult("snapshot", prompt)
            assertSoftly {
                choice.modalReq.modalOptionsList.map { it.grpId } shouldBe printed
                live.decisionSource shouldBe PromptDecisionSource.ForgeAi.name
                live.modalGrpIds shouldBe listOf(printed[1])
                rebuilt.decisionSource shouldBe PromptDecisionSource.ForgeAi.name
                rebuilt.modalGrpIds shouldBe live.modalGrpIds
            }
        }

        session(
            "advice uses the casting player for an opponent's spell cast from exile",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Mountain;Sol Ring;Ragavan, Nimble Pilferer
                humanlibrary=Mountain;Mountain
                aibattlefield=Goblin Piker
                ailibrary=Abrade;Mountain;Mountain
                """.trimIndent(),
            aiScript = listOf(ScriptedAction.DeclareNoBlockers),
            fullControl = true,
        ) {
            passUntil { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
            declareAttackers(listOf(human.battlefield.iid("Ragavan, Nimble Pilferer")))
            passUntil { game().phaseHandler.phase == PhaseType.MAIN2 } shouldBe true
            val abrade = ai.exile.iid("Abrade")
            val cast =
                allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.single {
                    it.actionType == ActionType.Cast && it.instanceId == abrade
                }
            submitAction(cast)
            val prompt = allMessages.last { it.hasCastingTimeOptionsReq() }
            val choice = prompt.castingTimeOptionsReq.castingTimeOptionReqList.single()
            val printed =
                bridge.cardRepository
                    .lookupModalOptions(choice.grpId)
                    .shouldNotBeNull()
                    .childGrpIds
            val live = consult("live", prompt)
            val rebuilt = consult("snapshot", prompt)
            assertSoftly {
                choice.affectedId shouldBe abrade
                choice.modalReq.modalOptionsList.map { it.grpId } shouldBe printed
                live.decisionSource shouldBe PromptDecisionSource.ForgeAi.name
                live.modalGrpIds shouldBe listOf(printed[0])
                rebuilt.decisionSource shouldBe PromptDecisionSource.ForgeAi.name
                rebuilt.modalGrpIds shouldBe live.modalGrpIds
            }
        }
    })

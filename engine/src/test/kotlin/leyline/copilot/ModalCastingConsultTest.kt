package leyline.copilot

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest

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
    })

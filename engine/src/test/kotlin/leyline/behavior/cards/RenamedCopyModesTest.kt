package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType

/** A copy that keeps its own name asks the modes of the face it copied, whatever became of the card it copied. */
class RenamedCopyModesTest :
    SessionTest({
        val originChangesBoard =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Chameleon, Master of Disguise;Cytoshape
            humanbattlefield=Island;Island;Island;Island;Island;Forest;Forest;Fervor;Grizzly Bears;Elder Gargaroth
            humanlibrary=Island;Island;Island
            ailibrary=Swamp;Swamp
            """.trimIndent()

        val tokenBoard =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Chameleon, Master of Disguise;Cackling Counterpart
            humanbattlefield=Island;Island;Island;Island;Island;Island;Island;Trufflesnout
            humanlibrary=Island;Island;Island
            ailibrary=Swamp;Swamp
            """.trimIndent()

        fun MatchFlowHarness.modeGrpIds(): List<Int> =
            allMessages
                .last { it.hasCastingTimeOptionsReq() }
                .castingTimeOptionsReq.castingTimeOptionReqList
                .single()
                .modalReq.modalOptionsList
                .map { it.grpId }

        session(
            "a renamed copy asks the modes it copied after the original becomes a copy of another creature",
            puzzle = originChangesBoard,
            fullControl = true,
        ) {
            castSpellByName("Chameleon, Master of Disguise")
            passUntil(maxPasses = 4) { allMessages.last().type == GREMessageType.OptionalActionMessage_695e }
            respondToOptionalAction(true)
            respondToSelectN(listOf(human.battlefield.iid("Elder Gargaroth")))
            passUntil(maxPasses = 4) { human.getZone(ZoneType.Battlefield).cards.any { it.isCloned } }
            val original = human.battlefield.card("Elder Gargaroth")
            castSpellByName("Cytoshape")
            selectTargets(listOf(bridge.instanceId(original)))
            passUntil(maxPasses = 4) { allMessages.last().hasSelectNReq() }
            respondToSelectN(listOf(human.battlefield.iid("Grizzly Bears")))
            passUntil(maxPasses = 4) { original.name == "Grizzly Bears" }
            passUntil(maxPasses = 6) { allMessages.last().hasDeclareAttackersReq() }
            declareAttackers(listOf(human.battlefield.iid("Chameleon, Master of Disguise")))
            passUntil(maxPasses = 4) { allMessages.any { it.hasCastingTimeOptionsReq() } }
            val modes = modeGrpIds()
            respondModalChoice(listOf(modes[1]))
            passUntil(maxPasses = 8) { game().stack.isEmpty }

            assertSoftly {
                modes shouldHaveSize 3
                human.life shouldBe 23
            }
        }

        session(
            "a token copy of a renamed copy asks the modes of the card it copies",
            puzzle = tokenBoard,
            fullControl = true,
        ) {
            castSpellByName("Chameleon, Master of Disguise")
            passUntil(maxPasses = 4) { allMessages.last().type == GREMessageType.OptionalActionMessage_695e }
            respondToOptionalAction(true)
            respondToSelectN(listOf(human.battlefield.iid("Trufflesnout")))
            passUntil(maxPasses = 4) { allMessages.any { it.hasCastingTimeOptionsReq() } }
            respondModalChoice(listOf(modeGrpIds().last()))
            passUntil(maxPasses = 8) { game().stack.isEmpty }
            val beforeToken = allMessages.size
            castSpellByName("Cackling Counterpart")
            selectTargets(listOf(human.battlefield.iid("Chameleon, Master of Disguise")))
            passUntil(maxPasses = 4) { allMessages.drop(beforeToken).any { it.hasCastingTimeOptionsReq() } }
            respondModalChoice(listOf(modeGrpIds().last()))
            passUntil(maxPasses = 8) { game().stack.isEmpty }

            human.life shouldBe 28
        }
    })

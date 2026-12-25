package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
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

        session(
            "a renamed copy of a back face asks that face's modes",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Chameleon, Master of Disguise
                humanbattlefield=Island;Island;Island;Island;Fervor;Teachings of the Kirin|Transformed
                humangraveyard=Grizzly Bears;Island
                humanlibrary=Island;Island;Island
                ailibrary=Swamp;Swamp
                """.trimIndent(),
            fullControl = true,
        ) {
            castSpellByName("Chameleon, Master of Disguise")
            passUntil(maxPasses = 4) { allMessages.last().type == GREMessageType.OptionalActionMessage_695e }
            respondToOptionalAction(true)
            passUntil(maxPasses = 6) { allMessages.last().hasDeclareAttackersReq() }
            declareAttackers(listOf(human.battlefield.iid("Chameleon, Master of Disguise")))
            passUntil(maxPasses = 4) { allMessages.any { it.hasCastingTimeOptionsReq() } }

            modeGrpIds() shouldHaveSize 2
        }

        session(
            "a renamed copy of an offspring token asks the token's modes",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Chameleon, Master of Disguise;Warren Warleader
                humanbattlefield=Island;Island;Island;Island;Plains;Plains;Plains;Plains;Plains;Plains;Fervor
                humanlibrary=Island;Island;Island
                ailibrary=Swamp;Swamp
                """.trimIndent(),
            fullControl = true,
        ) {
            val offspring =
                castSpellUntilCastingTimeOptionsReq("Warren Warleader")
                    .castingTimeOptionReqList
                    .single { it.castingTimeOptionType == CastingTimeOptionType.AdditionalCost }
            respondToOptionalCost(offspring.ctoId)
            passUntil(maxPasses = 6) { human.getZone(ZoneType.Battlefield).cards.any { it.isToken } }
            castSpellByName("Chameleon, Master of Disguise")
            passUntil(maxPasses = 4) { allMessages.last().type == GREMessageType.OptionalActionMessage_695e }
            respondToOptionalAction(true)
            val token = human.getZone(ZoneType.Battlefield).cards.single { it.isToken }
            respondToSelectN(listOf(bridge.instanceId(token)))
            passUntil(maxPasses = 6) { allMessages.last().hasDeclareAttackersReq() }
            val beforeAttack = allMessages.size
            declareAttackers(listOf(human.battlefield.iid("Chameleon, Master of Disguise")))
            val asked = mutableListOf<Int>()
            repeat(3) {
                val start = if (it == 0) beforeAttack else allMessages.size
                passUntil(maxPasses = 2) { allMessages.drop(start).any { msg -> msg.hasCastingTimeOptionsReq() } }
                val modes = modeGrpIds()
                asked += modes.size
                respondModalChoice(listOf(modes[1]))
            }

            asked shouldBe listOf(2, 2, 2)
        }

        session(
            "a renamed copy of an offspring token does not ask the modes of what the token became",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Chameleon, Master of Disguise;Warren Warleader;Cytoshape
                humanbattlefield=Island;Island;Island;Island;Island;Forest;Forest;Plains;Plains;Plains;Plains;Plains;Plains;Fervor;Trufflesnout
                humanlibrary=Island;Island;Island
                ailibrary=Swamp;Swamp
                """.trimIndent(),
            fullControl = true,
        ) {
            val offspring =
                castSpellUntilCastingTimeOptionsReq("Warren Warleader")
                    .castingTimeOptionReqList
                    .single { it.castingTimeOptionType == CastingTimeOptionType.AdditionalCost }
            respondToOptionalCost(offspring.ctoId)
            passUntil(maxPasses = 6) { human.getZone(ZoneType.Battlefield).cards.any { it.isToken } }
            val token = human.getZone(ZoneType.Battlefield).cards.single { it.isToken }
            castSpellByName("Chameleon, Master of Disguise")
            passUntil(maxPasses = 4) { allMessages.last().type == GREMessageType.OptionalActionMessage_695e }
            respondToOptionalAction(true)
            respondToSelectN(listOf(bridge.instanceId(token)))
            passUntil(maxPasses = 4) { human.battlefield.card("Chameleon, Master of Disguise").isCloned }
            castSpellByName("Cytoshape")
            selectTargets(listOf(bridge.instanceId(token)))
            passUntil(maxPasses = 4) { allMessages.last().hasSelectNReq() }
            respondToSelectN(listOf(human.battlefield.iid("Trufflesnout")))
            passUntil(maxPasses = 4) { token.name == "Trufflesnout" }
            passUntil(maxPasses = 6) { allMessages.last().hasDeclareAttackersReq() }
            val beforeAttack = allMessages.size
            declareAttackers(listOf(human.battlefield.iid("Chameleon, Master of Disguise")))
            passUntil(maxPasses = 2) { allMessages.drop(beforeAttack).any { it.hasSelectNReq() || it.hasCastingTimeOptionsReq() } }
            val labels =
                allMessages
                    .last()
                    .selectNReq.prompt.parametersList
                    .map { it.stringValue }

            assertSoftly {
                labels shouldHaveSize 2
                labels.firstOrNull().orEmpty() shouldContain "Rabbit"
            }
            respondToSelectN(listOf(2))
            // Warren Warleader's own trigger still asks its modes.
            passUntil(maxPasses = 2) { allMessages.last().hasCastingTimeOptionsReq() }
            modeGrpIds() shouldHaveSize 2
        }
    })

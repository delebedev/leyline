package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest

/**
 * An effect choice a triggered ability's sub-ability asks while the trigger resolves, with
 * no client modes for it, is offered by label and names the trigger's stack object.
 */
class ResolvingTriggerEffectChoiceTest :
    SessionTest({
        session(
            "a villainous choice a resolving trigger's sub-ability asks names the trigger",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Shock
                humanbattlefield=Mountain
                humanlibrary=Island;Island;Island
                aibattlefield=The Master, Gallifrey's End;Ornithopter
                ailibrary=Island;Island;Island
                """.trimIndent(),
            fullControl = true,
        ) {
            castSpellUntilSelectTargetsReq("Shock")
            selectTargets(listOf(ai.battlefield.iid("Ornithopter")))
            passUntil(maxPasses = 12) { allMessages.any { it.hasSelectNReq() } } shouldBe true
            val choice = lastSelectNReq()
            val stack =
                allMessages
                    .last { message ->
                        message.hasGameStateMessage() &&
                            message.gameStateMessage.zonesList.any { it.zoneId == ZoneIds.STACK }
                    }.gameStateMessage.zonesList
                    .single { it.zoneId == ZoneIds.STACK }
                    .objectInstanceIdsList
            val labels = choice.prompt.parametersList.map { it.stringValue }
            respondToSelectN(listOf(labels.indexOfFirst { "loses 4 life" in it } + 1))
            passUntil(maxPasses = 8) { game().stack.isEmpty }

            assertSoftly {
                stack shouldContain choice.sourceId
                human.life shouldBe 16
                ai.exile.card("Ornithopter")
            }
        }
    })

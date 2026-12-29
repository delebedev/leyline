package leyline.session.replacement

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest

class DamageRedirectionChoiceTest :
    SessionTest({
        for (chosen in listOf("Grizzly Bears", "Runeclaw Bear")) {
            session(
                "one redirected point asks once and goes to the chosen $chosen",
                puzzle = SHAMAN_PUZZLE,
                fullControl = true,
            ) {
                shield("Grizzly Bears")
                shield("Grizzly Bears")
                shield("Runeclaw Bear")
                val shaman = human.battlefield.iid("Shaman en-Kor")

                activateAbility("Prodigal Sorcerer") shouldBe true
                selectTargets(listOf(shaman))
                passUntil(maxPasses = 5) { allMessages.any { it.hasSelectNReq() } }
                val asked = allMessages.last { it.hasSelectNReq() }.selectNReq
                val labels = asked.prompt.parametersList.map { it.stringValue }
                labels shouldHaveSize 2
                respondToSelectN(listOf(asked.idsList[labels.indexOfFirst { chosen in it }]))
                resolveStack()

                assertSoftly {
                    damageOn(chosen) shouldBe 1
                    damageOn("Shaman en-Kor") shouldBe 0
                    allMessages.filter { it.hasSelectNReq() } shouldHaveSize 1
                }
            }
        }

        session(
            "two points ask once, then the remaining destination applies by itself",
            puzzle = SHAMAN_PUZZLE,
            fullControl = true,
        ) {
            shield("Grizzly Bears")
            shield("Runeclaw Bear")
            castSpellByName("Shock") shouldBe true
            selectTargets(listOf(human.battlefield.iid("Shaman en-Kor")))
            passUntil(maxPasses = 5) { allMessages.any { it.hasSelectNReq() } }
            respondToSelectN(
                listOf(
                    allMessages
                        .last { it.hasSelectNReq() }
                        .selectNReq.idsList
                        .first(),
                ),
            )
            resolveStack()

            assertSoftly {
                damageOn("Grizzly Bears") shouldBe 1
                damageOn("Runeclaw Bear") shouldBe 1
                damageOn("Shaman en-Kor") shouldBe 0
                allMessages.filter { it.hasSelectNReq() } shouldHaveSize 1
            }
        }
    })

private const val SHAMAN_PUZZLE = """
ActivePlayer=Human
ActivePhase=Main1
HumanLife=20
AILife=20
humanbattlefield=Shaman en-Kor;Grizzly Bears;Runeclaw Bear;Prodigal Sorcerer;Mountain
humanhand=Shock
humanlibrary=Island;Island
ailibrary=Island;Island
"""

private fun MatchFlowHarness.shield(recipient: String) {
    activateAbility("Shaman en-Kor") shouldBe true
    selectTargets(listOf(human.battlefield.iid(recipient)))
    resolveStack()
}

private fun MatchFlowHarness.damageOn(name: String): Int =
    human
        .getZone(ZoneType.Battlefield)
        .cards
        .single { it.name == name }
        .damage

/** Passes until the stack is empty; a full-control seat gets priority between resolutions. */
private fun MatchFlowHarness.resolveStack() {
    repeat(5) { if (!game().stack.isEmpty) passPriority() }
}

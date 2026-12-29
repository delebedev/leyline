package leyline.session.replacement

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
                respondToSelectN(listOf(asked.idsList[labels.indexOfFirst { "goes to $chosen" in it }]))
                resolveStack()

                assertSoftly {
                    human.battlefield.card(chosen).damage shouldBe 1
                    human.battlefield.card("Shaman en-Kor").damage shouldBe 0
                    allMessages.filter { it.hasSelectNReq() } shouldHaveSize 1
                }
            }
        }

        session(
            "two points ask once, then the remaining equal shields apply by themselves",
            puzzle = SHAMAN_PUZZLE,
            fullControl = true,
        ) {
            shield("Grizzly Bears")
            shield("Grizzly Bears")
            shield("Runeclaw Bear")
            castSpellByName("Shock") shouldBe true
            selectTargets(listOf(human.battlefield.iid("Shaman en-Kor")))
            passUntil(maxPasses = 5) { allMessages.any { it.hasSelectNReq() } }
            val asked = allMessages.last { it.hasSelectNReq() }.selectNReq
            val labels = asked.prompt.parametersList.map { it.stringValue }
            labels shouldHaveSize 2
            respondToSelectN(listOf(asked.idsList[labels.indexOfFirst { "goes to Runeclaw Bear" in it }]))
            resolveStack()

            assertSoftly {
                human.battlefield.card("Grizzly Bears").damage shouldBe 1
                human.battlefield.card("Runeclaw Bear").damage shouldBe 1
                human.battlefield.card("Shaman en-Kor").damage shouldBe 0
                allMessages.filter { it.hasSelectNReq() } shouldHaveSize 1
            }
        }

        session(
            "shields on two damaged en-Kor each name their own creature",
            puzzle = SHAMAN_PUZZLE.replace("Mountain", "Mountain;Mountain;Mountain;Nomads en-Kor").replace("Shock", "Pyroclasm"),
            fullControl = true,
        ) {
            for (protected in listOf("Shaman en-Kor", "Nomads en-Kor")) {
                for (recipient in listOf("Grizzly Bears", "Runeclaw Bear")) {
                    activateAbility(protected) shouldBe true
                    selectTargets(listOf(human.battlefield.iid(recipient)))
                    resolveStack()
                }
            }
            castSpellByName("Pyroclasm") shouldBe true
            passUntil(maxPasses = 5) { allMessages.any { it.hasSelectNReq() } }

            val labels =
                allMessages
                    .first { it.hasSelectNReq() }
                    .selectNReq.prompt.parametersList
                    .map { it.stringValue }
            assertSoftly {
                labels shouldHaveSize 4
                labels.toSet() shouldHaveSize 4
                labels.count { "damage to Nomads en-Kor" in it } shouldBe 2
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

/** Passes until the stack is empty; a full-control seat gets priority between resolutions. */
private fun MatchFlowHarness.resolveStack() {
    repeat(5) { if (!game().stack.isEmpty) passPriority() }
}

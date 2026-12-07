package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beInHandOf

/**
 * "Reveal the top N cards; choose a creature card and/or a land card from among them" asks
 * once per category over the revealed library cards, each choice optional and single.
 */
class RevealedCategoryChoiceTest :
    SessionTest({
        session(
            "Relentless Pursuit offers each revealed category and puts the chosen cards into hand",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Relentless Pursuit
                humanbattlefield=Forest;Forest;Forest
                humanlibrary=Grizzly Bears;Mountain;Lightning Bolt;Shock;Island
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val categories = mutableListOf<List<String>>()
            var req = castSpellUntilSelectNReq("Relentless Pursuit")
            repeat(2) {
                categories += req.idsList.map { checkNotNull(cardByIid(it)).name }
                assertSoftly {
                    req.minSel shouldBe 0
                    req.maxSel shouldBe 1
                }
                respondToSelectN(req.idsList)
                req = lastSelectNReq()
            }
            passUntilResolved()

            assertSoftly {
                categories shouldContainExactlyInAnyOrder listOf(listOf("Grizzly Bears"), listOf("Mountain"))
                "Grizzly Bears" should beInHandOf(human)
                "Mountain" should beInHandOf(human)
                listOf("Lightning Bolt", "Shock", "Relentless Pursuit").forEach { it should beInGraveyardOf(human) }
            }
        }

        session(
            "Green Sun's Twilight with X=1 offers each revealed category and puts the chosen cards into hand",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Green Sun's Twilight
                humanbattlefield=Forest;Forest
                humanlibrary=Grizzly Bears;Mountain;Lightning Bolt;Island
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            nextNumericInput(1)
            val chosen = mutableListOf<String>()
            var req = castSpellUntilSelectNReq("Green Sun's Twilight")
            repeat(2) {
                chosen += req.idsList.map { checkNotNull(cardByIid(it)).name }
                respondToSelectN(req.idsList)
                req = lastSelectNReq()
            }
            passUntilResolved()

            assertSoftly {
                chosen shouldContainExactlyInAnyOrder listOf("Grizzly Bears", "Mountain")
                "Grizzly Bears" should beInHandOf(human)
                "Mountain" should beInHandOf(human)
                "Green Sun's Twilight" should beInGraveyardOf(human)
            }
        }
    })

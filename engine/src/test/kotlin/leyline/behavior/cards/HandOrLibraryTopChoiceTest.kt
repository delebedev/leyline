package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest
import leyline.testkit.allGameObjects
import leyline.testkit.beInHandOf
import leyline.testkit.beInLibraryOf
import leyline.testkit.beOnBattlefieldOf
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.SelectNReq

/** "Reveal a card from your hand or the top of your library" offers both, and nothing deeper in the library. */
class HandOrLibraryTopChoiceTest :
    SessionTest({
        session("Eladamri puts a creature from the top of the library onto the battlefield", fullControl = true, puzzle = board(CREATURE)) {
            val otherSeat = SeatId(OPPONENT_SEAT)
            bridge.cutCoordinator.registerViewer(otherSeat)
            val req = activateEladamri(CREATURE)
            val beforeAnswer = bridge.cutCoordinator.drain(otherSeat).flatten()
            respondToSelectN(listOf(human.library.iid(CREATURE)))
            passUntil(maxPasses = 5) { game().stack.isEmpty } shouldBe true
            val afterAnswer = bridge.cutCoordinator.drain(otherSeat).flatten()
            val offered = (HAND + CREATURE).map { checkNotNull(bridge.cardRepository.findGrpIdByName(it)) }
            assertSoftly {
                req.idsList.size shouldBe 3
                CREATURE should beOnBattlefieldOf(human)
                HAND.forEach { it should beInHandOf(human) }
                NEXT should beInLibraryOf(human)
                beforeAnswer.none { it.hasSelectNReq() } shouldBe true
                beforeAnswer.allGameObjects().filter { it.grpId in offered }.shouldBeEmpty()
                afterAnswer.allGameObjects().map { it.grpId }.let { seen ->
                    seen shouldContain offered.last()
                    offered.dropLast(1).forEach { seen shouldNotContain it }
                }
            }
        }

        session("Eladamri still puts a creature from hand onto the battlefield", fullControl = true, puzzle = board(CREATURE)) {
            activateEladamri(CREATURE)
            respondToSelectN(listOf(human.hand.iid("Grizzly Bears")))
            passUntil(maxPasses = 5) { game().stack.isEmpty } shouldBe true
            assertSoftly {
                "Grizzly Bears" should beOnBattlefieldOf(human)
                "Shock" should beInHandOf(human)
                CREATURE should beInLibraryOf(human)
            }
        }

        session(
            "Eladamri may reveal a noncreature top card, which stays where it is",
            fullControl = true,
            puzzle = board("Sylvan Anthem"),
        ) {
            activateEladamri("Sylvan Anthem")
            respondToSelectN(listOf(human.library.iid("Sylvan Anthem")))
            passUntil(maxPasses = 5) { game().stack.isEmpty } shouldBe true
            assertSoftly {
                human.getCardsIn(ZoneType.Library).first().name shouldBe "Sylvan Anthem"
                HAND.forEach { it should beInHandOf(human) }
            }
        }
    })

private const val CREATURE = "Centaur Courser"
private const val NEXT = "Rumbling Baloth"
private val HAND = listOf("Grizzly Bears", "Shock")

private fun board(top: String) =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=${HAND.joinToString(";")}
    humanbattlefield=Eladamri, Korvecdal;Forest;Fyndhorn Elves;Llanowar Elves
    humanlibrary=$top;$NEXT;Island
    ailibrary=Mountain;Mountain;Mountain
    """.trimIndent()

/** Pays {G}, {T} and two tapped creatures, and returns the choice after checking what it offers. */
private fun MatchFlowHarness.activateEladamri(top: String): SelectNReq {
    activateAbility("Eladamri, Korvecdal") shouldBe true
    respondToEffectCost(listOf("Fyndhorn Elves", "Llanowar Elves").map { human.battlefield.iid(it) })
    passUntil(maxPasses = 5) { pendingPrompt()?.hasSelectNReq() == true } shouldBe true
    val prompt = checkNotNull(pendingPrompt())
    val req = prompt.selectNReq
    val offered = HAND.map { human.hand.iid(it) } + human.library.iid(top)
    assertSoftly {
        req.idsList shouldContainExactlyInAnyOrder offered
        req.unfilteredIdsList shouldContainExactlyInAnyOrder offered
        req.minSel shouldBe 1
        req.maxSel shouldBe 1
        prompt.prompt.promptId shouldBe PromptIds.CHOOSE_CARD
    }
    return req
}

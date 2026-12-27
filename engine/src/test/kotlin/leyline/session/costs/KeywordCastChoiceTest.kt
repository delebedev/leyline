package leyline.session.costs

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.battlefield
import leyline.testkit.graveyard
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.SelectNReq

private const val CASUALTY_SPELL = "Light 'Em Up"
private const val OFFSPRING_SPELL = "Pawpatch Recruit"
private const val EXPERTISE = "Kari Zev's Expertise"

private enum class EarlierCast(
    val description: String,
) {
    Declined("declining the cost"),
    Paid("paying the cost"),
    CancelledAtTargets("accepting and cancelling at targets"),
    CancelledAtSacrifice("accepting and cancelling at sacrifice"),
}

/** A binary keyword decision belongs to the cast for which the player answered it. */
class KeywordCastChoiceTest :
    SessionTest({
        for (earlier in EarlierCast.entries) {
            val copies = if (earlier == EarlierCast.Declined || earlier == EarlierCast.Paid) 2 else 1
            session(
                "a free cast asks about casualty after ${earlier.description} on the earlier cast",
                fullControl = true,
                forgeCatalog = true,
                puzzle = keywordBoard(CASUALTY_SPELL, copies),
            ) {
                castEarlierCasualtySpell(earlier)
                val choice = after { castWithExpertise(CASUALTY_SPELL) }.expectOneSelectNReq()
                val pay = earlier == EarlierCast.Declined
                after { answerKeyword(choice, pay) }.expectOneSelectTargetsReq()
                selectTargets(listOf(ai.battlefield.iid("Silvercoat Lion")))
                if (pay) {
                    payCasualtyAndRetarget("Runeclaw Bear", "Glory Seeker")
                }
                settleKeywordCast()
                assertSoftly {
                    ai.graveyard.card("Silvercoat Lion").name shouldBe "Silvercoat Lion"
                    val secondVictim = if (pay) ai.graveyard else ai.battlefield
                    secondVictim.card("Glory Seeker").name shouldBe "Glory Seeker"
                    val sacrifice = if (pay) human.graveyard else human.battlefield
                    sacrifice.card("Runeclaw Bear").name shouldBe "Runeclaw Bear"
                }
            }
        }

        session(
            "the next priority cast asks once and uses its own casualty answer",
            fullControl = true,
            forgeCatalog = true,
            puzzle = keywordBoard(CASUALTY_SPELL, 2),
        ) {
            castEarlierCasualtySpell(EarlierCast.Declined)
            after { choosePriorityKeyword(CASUALTY_SPELL, pay = true) }.expectOneSelectTargetsReq()
            selectTargets(listOf(ai.battlefield.iid("Silvercoat Lion")))
            payCasualtyAndRetarget("Runeclaw Bear", "Glory Seeker")
            settleKeywordCast()
            assertSoftly {
                human.graveyard.card("Runeclaw Bear").name shouldBe "Runeclaw Bear"
                ai.graveyard.card("Silvercoat Lion").name shouldBe "Silvercoat Lion"
                ai.graveyard.card("Glory Seeker").name shouldBe "Glory Seeker"
            }
        }

        session(
            "a free offspring spell asks and creates a token after an earlier decline",
            fullControl = true,
            forgeCatalog = true,
            puzzle = keywordBoard(OFFSPRING_SPELL, 2),
        ) {
            choosePriorityKeyword(OFFSPRING_SPELL, pay = false)
            settleKeywordCast()
            human.getCardsIn(ZoneType.Battlefield).count { it.isToken && it.name == OFFSPRING_SPELL } shouldBe 0

            val choice = after { castWithExpertise(OFFSPRING_SPELL) }.expectOneSelectNReq()
            val tapped = human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped }
            answerKeyword(choice, pay = true)
            settleKeywordCast()
            val recruits = human.getCardsIn(ZoneType.Battlefield).filter { it.name == OFFSPRING_SPELL }
            assertSoftly {
                recruits.count { !it.isToken } shouldBe 2
                recruits.single { it.isToken }.netPower shouldBe 1
                recruits.single { it.isToken }.netToughness shouldBe 1
                human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped } shouldBe tapped + 2
            }
        }
    })

private fun keywordBoard(
    spell: String,
    copies: Int,
): String =
    """
    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=${List(copies) { spell }.joinToString(";")};$EXPERTISE;Plains
    humanbattlefield=Ornithopter;Grizzly Bears;Runeclaw Bear;${List(8) { "Mountain" }.joinToString(";")};Forest;Forest;Forest
    aibattlefield=Goblin Piker;Youthful Knight;Silvercoat Lion;Glory Seeker
    humanlibrary=Mountain;Mountain;Mountain
    ailibrary=Mountain;Mountain;Mountain
    """.trimIndent()

private fun MatchFlowHarness.choosePriorityKeyword(
    spell: String,
    pay: Boolean,
) {
    val choice = after { castSpellByName(spell) shouldBe true }.expectOneCastingTimeOptionsReq()
    choice.castingTimeOptionReqCount shouldBe 2
    val option = choice.castingTimeOptionReqList.single { (it.ctoId != 0) == pay }
    respondToOptionalCost(option.ctoId)
}

private fun MatchFlowHarness.castEarlierCasualtySpell(earlier: EarlierCast) {
    after { choosePriorityKeyword(CASUALTY_SPELL, pay = earlier != EarlierCast.Declined) }.expectOneSelectTargetsReq()
    if (earlier != EarlierCast.CancelledAtTargets) {
        selectTargets(listOf(ai.battlefield.iid("Goblin Piker")))
    }
    when (earlier) {
        EarlierCast.Declined -> settleKeywordCast()
        EarlierCast.Paid -> {
            payCasualtyAndRetarget("Grizzly Bears", "Youthful Knight")
            settleKeywordCast()
        }
        EarlierCast.CancelledAtTargets, EarlierCast.CancelledAtSacrifice -> {
            val prompt = allMessages.last { it.hasSelectTargetsReq() || it.hasPayCostsReq() }
            prompt.hasPayCostsReq() shouldBe (earlier == EarlierCast.CancelledAtSacrifice)
            prompt.allowCancel shouldBe AllowCancel.Abort
            cancelAction()
            game().stack.isEmpty shouldBe true
        }
    }
}

private fun MatchFlowHarness.payCasualtyAndRetarget(
    sacrifice: String,
    target: String,
) {
    respondToEffectCost(listOf(human.battlefield.iid(sacrifice)))
    passUntil(maxPasses = 6) { bridge.cutCoordinator.targeting.current() != null } shouldBe true
    selectTargets(listOf(ai.battlefield.iid(target)))
}

private fun MatchFlowHarness.castWithExpertise(spell: String) {
    holdNextOptionalAction()
    castSpellByName(EXPERTISE) shouldBe true
    selectTargets(listOf(human.battlefield.iid("Ornithopter")))
    val mark = messageSnapshot()

    fun freeOffer() =
        messagesSince(mark).lastOrNull {
            it.hasActionsAvailableReq() && it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL
        }
    passUntil(maxPasses = 8) { freeOffer() != null } shouldBe true
    submitAction(
        checkNotNull(freeOffer()).actionsAvailableReq.actionsList.single {
            it.actionType == ActionType.Cast && cardName(it.instanceId) == spell
        },
    )
}

private fun MatchFlowHarness.answerKeyword(
    choice: SelectNReq,
    pay: Boolean,
) {
    val labels =
        choice.prompt.parametersList
            .filter { it.parameterName == "Choice" }
            .map { it.stringValue }
    labels shouldBe listOf("Yes", "No")
    choice.idsCount shouldBe labels.size
    respondToSelectN(listOf(choice.getIds(if (pay) 0 else 1)))
}

private fun MatchFlowHarness.settleKeywordCast() {
    passUntil(maxPasses = 8) { game().stack.isEmpty } shouldBe true
}

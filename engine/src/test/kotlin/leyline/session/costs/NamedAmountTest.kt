package leyline.session.costs

import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.copilot.consult
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.NumericInputType

/** Every number that is not the card's X says what it is for. */
class NamedAmountTest :
    SessionTest({
        fun board(
            hand: String,
            battlefield: String,
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$hand
            humanbattlefield=$battlefield
            humanlibrary=${List(8) { "Island" }.joinToString(";")}
            aibattlefield=Ornithopter;Memnite
            ailibrary=${List(8) { "Mountain" }.joinToString(";")}
            """.trimIndent()

        session(
            "Comet Storm names its kicks and still asks for X",
            fullControl = true,
            puzzle = board("Comet Storm", lands("Mountain", 5)),
        ) {
            holdNextNumericInput()
            castSpellByName("Comet Storm") shouldBe true
            val kicks = numbers().single()
            nextNumericInput(2)
            respondToNumericInput(1)
            val x = numbers().last()
            selectTargets(listOf(ai.battlefield.iid("Ornithopter"), ai.battlefield.iid("Memnite")))
            passUntilResolved()
            assertSoftly {
                kicks.instruction() shouldBe "Choose Amount for Multikicker: {1}"
                kicks.numericInputReq.numericInputType shouldBe NumericInputType.ChooseAnyAmount
                x.instruction() shouldBe null
                x.numericInputReq.numericInputType shouldBe NumericInputType.ChooseX_ad80
                x.numericInputReq.maxValue shouldBe 2
                numbers().size shouldBe 2
                ai.getCardsIn(ZoneType.Battlefield).map { it.name }.shouldBeEmpty()
            }
        }

        class Ask(
            val card: String,
            val battlefield: String,
            val instruction: String,
            val max: Int,
            /** Forge AI's number, or the least when the number is a cost. */
            val automatic: Int? = null,
            val targets: MatchFlowHarness.() -> List<Int> = { emptyList() },
        )

        val asks =
            listOf(
                Ask("Shattering Spree", lands("Mountain", 3), "Choose Amount for Replicate: {R}", max = 2, automatic = 0),
                Ask("Ultramarines Honour Guard", lands("Plains", 8), "Choose amount for Squad: {2}", max = 2, automatic = 0),
                Ask("Temporary Truce", lands("Plains", 2), "How many cards do you want to draw?", max = 2, automatic = 2),
                Ask(
                    "Harnessed Lightning",
                    lands("Mountain", 2),
                    "Choose amount of energy to pay for Harnessed Lightning",
                    max = 3,
                ) { listOf(ai.battlefield.iid("Ornithopter")) },
                Ask(
                    "Bioshift",
                    "Forest;Grizzly Bears|Counters:P1P1=3;Runeclaw Bear",
                    "Take how many +1/+1 counters from Grizzly Bears?",
                    max = 3,
                    automatic = 3,
                ) { listOf(human.battlefield.iid("Grizzly Bears"), human.battlefield.iid("Runeclaw Bear")) },
            )
        for (ask in asks) {
            session("${ask.card} says what its number is for", fullControl = true, puzzle = board(ask.card, ask.battlefield)) {
                holdNextNumericInput()
                castSpellByName(ask.card) shouldBe true
                if (numbers().isEmpty()) {
                    ask.targets(this).takeIf { it.isNotEmpty() }?.let { selectTargets(it) }
                    passUntil { allMessages.last().hasNumericInputReq() || allMessages.last().hasOptionalActionMessage() } shouldBe true
                    if (numbers().isEmpty()) respondToOptionalAction(true)
                }
                val request = numbers().single()
                assertSoftly {
                    request.instruction() shouldBe ask.instruction
                    request.numericInputReq.numericInputType shouldBe NumericInputType.ChooseAnyAmount
                    request.numericInputReq.minValue shouldBe 0
                    request.numericInputReq.maxValue shouldBe ask.max
                    ask.automatic?.let { consult("live", request).numericValue shouldBe it }
                }
                respondToNumericInput(1)
                if (ask.card == "Bioshift") {
                    human.battlefield.card("Runeclaw Bear").getCounters(CounterEnumType.P1P1) shouldBe 1
                }
            }
        }

        session(
            "Trade Secrets: Forge's AI answers for the draw that asks, not for the repeat after it",
            fullControl = true,
            puzzle = board("Trade Secrets;Island;Island;Island;Island;Island", lands("Island", 3)),
        ) {
            holdNextNumericInput()
            castSpellByName("Trade Secrets") shouldBe true
            selectTargets(listOf(2))
            passUntil { allMessages.last().hasOptionalActionMessage() } shouldBe true
            respondToOptionalAction(true)
            passUntil { allMessages.last().hasNumericInputReq() } shouldBe true
            consult("live", numbers().last()).numericValue shouldBe 4
        }

        for ((counter, removed) in listOf(CounterEnumType.POISON to 0, CounterEnumType.ENERGY to 4)) {
            session(
                "Price of Betrayal: Forge's AI removes $removed of an opponent's 4 ${counter.name} counters",
                fullControl = true,
                puzzle = board("Price of Betrayal", "Swamp"),
            ) {
                ai.setCounters(counter, 4, ai, true)
                holdNextNumericInput()
                castSpellByName("Price of Betrayal") shouldBe true
                selectTargets(listOf(2))
                passUntil { allMessages.last().hasNumericInputReq() } shouldBe true
                consult("live", numbers().last()).numericValue shouldBe removed
            }
        }

        session(
            "Leyline Tyrant's payment is an X, although Forge gives it a title",
            fullControl = true,
            puzzle = board("Doom Blade", "Leyline Tyrant;Swamp;Swamp;Mountain;Mountain"),
        ) {
            holdNextNumericInput()
            castSpellByName("Doom Blade") shouldBe true
            selectTargets(listOf(human.battlefield.iid("Leyline Tyrant")))
            passUntil { allMessages.last().hasOptionalActionMessage() } shouldBe true
            respondToOptionalAction(true)
            val request = numbers().single()
            assertSoftly {
                request.numericInputReq.numericInputType shouldBe NumericInputType.ChooseX_ad80
                request.instruction() shouldBe null
            }
        }

        session(
            "Plunge into Darkness asks for life, not X",
            fullControl = true,
            puzzle = board("Plunge into Darkness", lands("Swamp", 2)),
        ) {
            castSpellByName("Plunge into Darkness") shouldBe true
            holdNextNumericInput()
            respondToOptionalCost(0) // no entwine
            val modes =
                allMessages
                    .last { it.hasCastingTimeOptionsReq() }
                    .castingTimeOptionsReq.castingTimeOptionReqList
                    .first { it.hasModalReq() }
                    .modalReq.modalOptionsList
            respondModalChoice(listOf(modes[1].grpId))
            passUntil { allMessages.last().hasNumericInputReq() } shouldBe true
            numbers().single().instruction() shouldBe "Choose amount of life to pay for Plunge into Darkness"
        }
    })

private fun lands(
    name: String,
    count: Int,
) = List(count) { name }.joinToString(";")

private fun MatchFlowHarness.numbers() = allMessages.filter { it.hasNumericInputReq() }

private fun GREToClientMessage.instruction() = prompt.parametersList.singleOrNull { it.parameterName == "instruction" }?.stringValue

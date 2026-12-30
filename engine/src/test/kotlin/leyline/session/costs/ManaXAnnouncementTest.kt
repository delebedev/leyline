package leyline.session.costs

import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.config.CostChoicePresentation
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beInHandOf
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.FailureReason
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.NumericInputType
import wotc.mtgo.gre.external.messaging.Messages.ParameterType

private const val HYDRA = "Mistcutter Hydra"
private const val BALLISTA = "Walking Ballista"
private const val ZIMONE = "Zimone, Infinite Analyst|Counters:P1P1=3"
private const val FORESTS = "Forest;Forest;Forest;Forest"
private const val REDUCTION = "Cost reduction covers 3 generic mana of the X cost."

class ManaXAnnouncementTest :
    SessionTest({
        for (presentation in CostChoicePresentation.entries) {
            session(
                "Zimone covers three mana for X in $presentation presentation",
                puzzle = board(HYDRA, "$FORESTS;$ZIMONE"),
                fullControl = true,
                costChoicePresentation = presentation,
            ) {
                val request = castAt(HYDRA, 6)
                passUntilResolved()
                assertSoftly {
                    request.numericInputReq.maxValue shouldBe 6
                    request.numericInputReq.numericInputType shouldBe NumericInputType.ChooseX_ad80
                    request.prompt.parametersList.map { it.parameterName to it.type } shouldBe
                        if (presentation == CostChoicePresentation.Native) {
                            listOf("CardId" to ParameterType.Number)
                        } else {
                            listOf("CardId" to ParameterType.Number, "instruction" to ParameterType.NonLocalizedString)
                        }
                    request.instruction() shouldBe REDUCTION.takeIf { presentation == CostChoicePresentation.ForgeText }
                    human.battlefield.card(HYDRA).getCounters(CounterEnumType.P1P1) shouldBe 6
                }
            }
        }

        session(
            "Blaze still asks for X when one Mountain pays only for X=0",
            puzzle = board("Blaze", "Mountain"),
            fullControl = true,
        ) {
            val request = castAt("Blaze", 0)
            selectTargets(listOf(2))
            assertSoftly {
                request.numericInputReq.maxValue shouldBe Int.MAX_VALUE
                game().stack.peekAbility().xManaCostPaid shouldBe 0
            }
        }

        session("a free Walking Ballista is cast only after choosing X=0", puzzle = board(BALLISTA, ""), fullControl = true) {
            holdNextNumericInput()
            castSpellByName(BALLISTA) shouldBe true
            val request = allMessages.single { it.hasNumericInputReq() }
            assertSoftly {
                request.numericInputReq.maxValue shouldBe Int.MAX_VALUE
                request.numericInputReq.numericInputType shouldBe NumericInputType.ChooseX_ad80
                request.allowCancel shouldBe AllowCancel.No_a526
                request.prompt.parametersList.map { it.parameterName } shouldBe listOf("CardId")
            }
            respondToNumericInput(0)
            game().stack.peekAbility().xManaCostPaid shouldBe 0
            passUntilResolved()
            BALLISTA should beInGraveyardOf(human)
        }

        session("an unpayable higher X returns Walking Ballista to hand", puzzle = board(BALLISTA, "")) {
            holdNextNumericInput()
            castSpellByName(BALLISTA) shouldBe true
            allMessages.single { it.hasNumericInputReq() }.numericInputReq.maxValue shouldBe Int.MAX_VALUE
            val start = messageSnapshot()
            respondToNumericInput(1)
            assertSoftly {
                messagesSince(start).single { it.hasIllegalRequestMessage() }.illegalRequestMessage.reason shouldBe
                    FailureReason.UnpayableCost
                BALLISTA should beInHandOf(human)
                game().stack.isEmpty shouldBe true
            }
        }

        session(
            "without Zimone, four Forests buy X up to three",
            puzzle = board(HYDRA, FORESTS),
            fullControl = true,
            costChoicePresentation = CostChoicePresentation.ForgeText,
        ) {
            val request = castAt(HYDRA, 3)
            passUntilResolved()
            assertSoftly {
                request.numericInputReq.maxValue shouldBe 3
                request.instruction() shouldBe null
                human.battlefield.card(HYDRA).getCounters(CounterEnumType.P1P1) shouldBe 3
            }
        }

        session(
            "a second X spell gets no reduction even after Zimone gains counters",
            puzzle = board("$HYDRA;$HYDRA", "$FORESTS;$ZIMONE"),
            fullControl = true,
            costChoicePresentation = CostChoicePresentation.ForgeText,
        ) {
            val first = castAt(HYDRA, 1)
            passUntilResolved()
            val second = castAt(HYDRA, 2)
            passUntilResolved()
            assertSoftly {
                first.instruction() shouldBe REDUCTION
                second.instruction() shouldBe null
                second.numericInputReq.maxValue shouldBe 2
                human.battlefield.card("Zimone, Infinite Analyst").getCounters(CounterEnumType.P1P1) shouldBe 5
            }
        }

        session(
            "Treasure keeps X open and can pay beyond the land-only bound",
            puzzle = board(HYDRA, "$FORESTS;T:c_a_treasure_sac"),
            fullControl = true,
            costChoicePresentation = CostChoicePresentation.ForgeText,
        ) {
            val request = castAt(HYDRA, 4)
            passUntilResolved()
            assertSoftly {
                request.numericInputReq.maxValue shouldBe Int.MAX_VALUE
                request.instruction() shouldBe null
                human.battlefield.card(HYDRA).getCounters(CounterEnumType.P1P1) shouldBe 4
                human.getCardsIn(ZoneType.Battlefield).count { it.isToken } shouldBe 0
            }
        }

        for (
        (card, max, counters) in
        listOf(
            Triple("Hangarback Walker", 3, CounterEnumType.P1P1),
            Triple("Astral Cornucopia", 2, CounterEnumType.CHARGE),
        )
        ) {
            session(
                "$card shows the reduction in generic mana, not units of X",
                puzzle = board(card, "$FORESTS;$ZIMONE"),
                fullControl = true,
                costChoicePresentation = CostChoicePresentation.ForgeText,
            ) {
                val request = castAt(card, max)
                passUntilResolved()
                assertSoftly {
                    request.numericInputReq.maxValue shouldBe max
                    request.instruction() shouldBe REDUCTION
                    human.battlefield.card(card).getCounters(counters) shouldBe max
                }
            }
        }

        session(
            "the commander tax on The Goose Mother leaves mana for only X=1",
            puzzle =
                board("", "$FORESTS;Island") +
                    "\nhumancommand=The Goose Mother|IsCommander|CommanderCast:1",
            fullControl = true,
        ) {
            val request = castAt("The Goose Mother", 1, ZoneType.Command)
            passUntilResolved()
            assertSoftly {
                request.numericInputReq.maxValue shouldBe 1
                human.battlefield.card("The Goose Mother").getCounters(CounterEnumType.P1P1) shouldBe 1
                human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped } shouldBe 5
            }
        }

        session(
            "a kicked Comet Storm uses the caster's mana at a four-player table",
            puzzle =
                """
                [metadata]
                Name:Comet Storm in a pod
                Players:4
                Goal:Win
                Turns:3
                [state]
                """.trimIndent() + "\n" +
                    board("Comet Storm", "Mountain;Mountain;Mountain;Mountain;Mountain") +
                    "\np2life=20\np3life=20\np2library=Island;Island;Island\np3library=Island;Island;Island",
            fullControl = true,
        ) {
            holdNextNumericInput()
            castSpellByName("Comet Storm") shouldBe true
            nextNumericInput(2)
            respondToNumericInput(1)
            val x = allMessages.last { it.hasNumericInputReq() }
            selectTargets(listOf(2, 4))
            passUntilResolved()
            assertSoftly {
                x.numericInputReq.maxValue shouldBe 2
                x.systemSeatIdsList shouldBe listOf(1)
                (2..4).map { bridge.getPlayer(SeatId(it))?.life } shouldBe listOf(18, 20, 18)
            }
        }
    })

private fun board(
    hand: String,
    battlefield: String,
) = """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=$hand
    humanbattlefield=$battlefield
    humanlibrary=Forest;Forest;Forest
    ailibrary=Island;Island;Island
    """.trimIndent()

private fun MatchFlowHarness.castAt(
    card: String,
    x: Int,
    zone: ZoneType = ZoneType.Hand,
): GREToClientMessage {
    val start = messageSnapshot()
    nextNumericInput(x)
    castSpellByName(card, zone = zone) shouldBe true
    return messagesSince(start).single { it.hasNumericInputReq() }
}

private fun GREToClientMessage.instruction() = prompt.parametersList.singleOrNull { it.parameterName == "instruction" }?.stringValue

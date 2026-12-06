package leyline.copilot

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.SimClientTag
import leyline.bridge.types.SeatId
import leyline.testkit.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionReq
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionsReq
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/**
 * Supplied decisions for the choices made while casting a spell, realized
 * against a live game and delivered as the endpoint's caller would send them.
 */
@Suppress("MissingAssertSoftly", "TierPlacementCheck") // The supplied responses drive the session's own cast loop.
class SuppliedCastDecisionTest :
    FunSpec({
        tags(SimClientTag)

        fun prompt(
            type: GREMessageType,
            configure: GREToClientMessage.Builder.() -> Unit = {},
        ): GREToClientMessage =
            GREToClientMessage
                .newBuilder()
                .setType(type)
                .setGameStateId(17)
                .setMsgId(29)
                .apply(configure)
                .build()

        /** Runs [block] on a fresh harness and shuts it down whatever the outcome. */
        fun withHarness(
            harness: MatchFlowHarness,
            block: MatchFlowHarness.() -> Unit,
        ) = try {
            harness.block()
        } finally {
            harness.shutdown()
        }

        fun CopilotProposal.decodedResponses(): List<ClientToGREMessage> =
            responses.map { hex ->
                ClientToGREMessage.parseFrom(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
            }

        test("a supplied optional cost repeats its row's type and a ChooseOrCost branch is supplied as alternate_cost") {
            withHarness(MatchFlowHarness()) {
                val harness = this
                connectAndKeepPuzzleText(SUPPLIED_BLIGHT_BRANCH_PUZZLE)
                val bears = human.battlefield.iid("Grizzly Bears")
                val courser = ai.battlefield.iid("Centaur Courser")
                harness.castSpellByName("Bogslither's Embrace").shouldBeTrue()
                val cto = harness.pendingPrompt().shouldNotBeNull()
                cto.type shouldBe GREMessageType.CastingTimeOptionsReq_695e
                val row = cto.castingTimeOptionsReq.castingTimeOptionReqList.single()
                row.castingTimeOptionType shouldBe CastingTimeOptionType.ChooseOrCost
                val blight = row.selectNReq.idsList.first()

                val asOptional = harness.matchSession().copilotRealize(SuppliedDecision(intent = "optional_cost", ctoId = row.ctoId))
                asOptional.intent shouldBe "unrealizable"
                asOptional.reason shouldBe
                    "ctoId ${row.ctoId} is a ChooseOrCost row; answer it with alternate_cost and the branch in targets"
                asOptional.responses shouldBe emptyList()
                harness.matchSession().copilotRealize(SuppliedDecision(intent = "optional_cost", ctoId = 0)).reason shouldBe
                    "optional_cost ctoId 0 declines a Done row, which the prompt does not offer"
                harness
                    .matchSession()
                    .copilotRealize(
                        SuppliedDecision(intent = "alternate_cost", ctoId = row.ctoId, targets = listOf(99)),
                    ).reason shouldBe
                    "ChooseOrCost row ${row.ctoId} offers branches ${row.selectNReq.idsList}, not 99"

                val branch =
                    harness.matchSession().copilotRealize(
                        SuppliedDecision(intent = "alternate_cost", ctoId = row.ctoId, targets = listOf(blight)),
                    )
                branch.intent shouldBe "alternate_cost"
                val response = branch.decodedResponses().single()
                // protocol: CastingTimeOptionsReq.resp-branch
                assertSoftly(response.castingTimeOptionsResp.castingTimeOptionResp) {
                    castingTimeOptionType shouldBe CastingTimeOptionType.ChooseOrCost
                    ctoId shouldBe row.ctoId
                    selectNResp.idsList shouldBe listOf(blight)
                }

                harness.send(response)
                harness.drainSink()
                harness.pendingPrompt().shouldNotBeNull().type shouldBe GREMessageType.SelectTargetsReq_695e
                harness.selectTargets(listOf(courser))
                harness.selectTargets(listOf(bears))
                harness.passUntilResolved()
                human.battlefield.card("Grizzly Bears").netToughness shouldBe 1
                ai.exile.card("Centaur Courser").shouldNotBeNull()
            }
        }

        test("a supplied optional cost refuses a row that is not an optional cost and answers a cost row with its type") {
            withHarness(MatchFlowHarness(seed = 7L, deckList = "60 Forest")) {
                connectAndKeep()
                val service = CopilotProposalService(bridge, SeatId(1))

                fun row(
                    ctoId: Int,
                    type: CastingTimeOptionType,
                ) = CastingTimeOptionReq.newBuilder().setCtoId(ctoId).setCastingTimeOptionType(type)
                val request =
                    prompt(GREMessageType.CastingTimeOptionsReq_695e) {
                        setCastingTimeOptionsReq(
                            CastingTimeOptionsReq
                                .newBuilder()
                                .addCastingTimeOptionReq(row(4, CastingTimeOptionType.Bargain))
                                .addCastingTimeOptionReq(row(0, CastingTimeOptionType.Done).setIsRequired(true)),
                        )
                    }
                val modal =
                    prompt(GREMessageType.CastingTimeOptionsReq_695e) {
                        setCastingTimeOptionsReq(
                            CastingTimeOptionsReq.newBuilder().addCastingTimeOptionReq(
                                row(3, CastingTimeOptionType.Modal_a7b4).setIsRequired(true),
                            ),
                        )
                    }

                // protocol: CastingTimeOptionsReq.resp-cost-type
                service
                    .realize(request, SuppliedDecision(intent = "optional_cost", ctoId = 4))
                    .decodedResponses()
                    .single()
                    .castingTimeOptionsResp.castingTimeOptionResp
                    .castingTimeOptionType shouldBe CastingTimeOptionType.Bargain
                service
                    .realize(request, SuppliedDecision(intent = "optional_cost", ctoId = 0))
                    .decodedResponses()
                    .single()
                    .castingTimeOptionsResp.castingTimeOptionResp
                    .castingTimeOptionType shouldBe CastingTimeOptionType.Done
                service.realize(request, SuppliedDecision(intent = "optional_cost", ctoId = 9)).reason shouldBe
                    "prompt offers no row with ctoId 9"
                service.realize(modal, SuppliedDecision(intent = "optional_cost", ctoId = 3)).reason shouldBe
                    "ctoId 3 is a Modal_a7b4 row, not an optional cost"
            }
        }
    })

private val SUPPLIED_BLIGHT_BRANCH_PUZZLE =
    """
    [metadata]
    Name:Supplied Blight Branch
    Goal:Win
    Turns:2
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Bogslither's Embrace
    humanbattlefield=Swamp;Swamp;Swamp;Swamp;Swamp;Grizzly Bears
    humanlibrary=Swamp
    aibattlefield=Centaur Courser
    ailibrary=Mountain
    """.trimIndent()

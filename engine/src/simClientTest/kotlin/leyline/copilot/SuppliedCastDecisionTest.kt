package leyline.copilot

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.SimClientTag
import leyline.bridge.types.SeatId
import leyline.testkit.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AutoPassPriority
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionReq
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionsReq
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/**
 * Supplied decisions for the choices made while casting a spell, its payment
 * and the priority after it, realized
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
        test("a supplied perform on a mana payment picks one offered payment action") {
            withHarness(MatchFlowHarness()) {
                connectAndKeepPuzzleText(SUPPLIED_WATERBEND_PUZZLE)
                val merfolk = human.battlefield.iid("Coral Merfolk")

                fun deliver(supplied: SuppliedDecision): CopilotProposal {
                    val proposal = matchSession().copilotRealize(supplied)
                    send(proposal.decodedResponses().single())
                    drainSink()
                    return proposal
                }

                castSpellByName("Ruinous Waterbending").shouldBeTrue()
                val waterbend =
                    pendingPrompt()
                        .shouldNotBeNull()
                        .castingTimeOptionsReq.castingTimeOptionReqList
                        .single { it.castingTimeOptionType == CastingTimeOptionType.AdditionalCost }
                deliver(SuppliedDecision(intent = "optional_cost", ctoId = waterbend.ctoId))
                val payment = pendingPrompt().shouldNotBeNull()
                payment.type shouldBe GREMessageType.PayCostsReq_695e
                val offered =
                    payment.payCostsReq.paymentActions.actionsList
                        .single { it.instanceId == merfolk }

                matchSession().copilotRealize(SuppliedDecision(intent = "perform", card = 999_999)).reason shouldBe
                    "prompt offers no perform action for card 999999"
                matchSession().copilotRealize(SuppliedDecision(intent = "perform", card = merfolk, holdPriority = true)).reason shouldBe
                    "holdPriority applies to an action offered at priority, not perform on PayCostsReq_695e"
                val proposal = deliver(SuppliedDecision(intent = "perform", card = merfolk))
                proposal.intent shouldBe "perform"
                proposal
                    .decodedResponses()
                    .single()
                    .performActionResp.actionsList shouldBe listOf(offered)

                // protocol: PayCostsReq.mana-step
                val remaining = pendingPrompt().shouldNotBeNull()
                assertSoftly {
                    remaining.type shouldBe GREMessageType.PayCostsReq_695e
                    remaining.gameStateId shouldNotBe payment.gameStateId
                    remaining.payCostsReq.paymentActions.actionsList
                        .map { it.instanceId } shouldNotContain merfolk
                    remaining.payCostsReq.manaCostList.sumOf { it.count } shouldBe
                        payment.payCostsReq.manaCostList.sumOf { it.count } - 1
                }

                deliver(SuppliedDecision(intent = "perform", card = human.battlefield.iid("Grizzly Bears")))
                val ring = human.battlefield.iid("Sol Ring")
                val ringOffers =
                    pendingPrompt()
                        .shouldNotBeNull()
                        .payCostsReq.paymentActions.actionsList
                        .filter { it.instanceId == ring }
                val mana = ringOffers.single { it.actionType == ActionType.ActivateMana }
                matchSession()
                    .copilotRealize(SuppliedDecision(intent = "perform", card = ring, abilityGrpId = mana.abilityGrpId))
                    .decodedResponses()
                    .single()
                    .performActionResp.actionsList shouldBe listOf(mana)
                deliver(SuppliedDecision(intent = "perform", card = ring))
                    .decodedResponses()
                    .single()
                    .performActionResp.actionsList shouldBe listOf(ringOffers.single { it.actionType == ActionType.MakePayment })
                deliver(SuppliedDecision(intent = "perform", card = human.battlefield.iid("Manalith")))
                deliver(SuppliedDecision(intent = "pass"))
                passUntilResolved(maxPasses = 8)
                human.graveyard.card("Ruinous Waterbending").shouldNotBeNull()
                human.graveyard.card("Coral Merfolk").shouldNotBeNull()
            }
        }

        test("a supplied cast that holds priority keeps the seat's window over its own spell") {
            fun MatchFlowHarness.castBears(holdPriority: Boolean?) {
                connectAndKeepPuzzleText(SUPPLIED_HOLD_PUZZLE)
                val cast =
                    matchSession().copilotRealize(
                        SuppliedDecision(intent = "cast", card = human.hand.iid("Grizzly Bears"), holdPriority = holdPriority),
                    )
                cast.holdPriority shouldBe holdPriority?.takeIf { it }
                val response = cast.decodedResponses().single()
                response.performActionResp.autoPassPriority shouldBe
                    if (holdPriority == true) AutoPassPriority.No_a099 else AutoPassPriority.None_a099
                send(response)
                drainSink()
                pendingPrompt().shouldNotBeNull().type shouldBe GREMessageType.ActionsAvailableReq_695e
            }

            // protocol: Priority.action-hold
            withHarness(MatchFlowHarness()) {
                castBears(holdPriority = true)
                game().stack.size() shouldBe 1
                game()
                    .stack
                    .first()
                    .sourceCard.name shouldBe "Grizzly Bears"
            }
            withHarness(MatchFlowHarness()) {
                connectAndKeepPuzzleText(SUPPLIED_HOLD_TARGET_PUZZLE)
                val cast =
                    matchSession().copilotRealize(
                        SuppliedDecision(intent = "cast", card = human.hand.iid("Shock"), holdPriority = true),
                    )
                send(cast.decodedResponses().single())
                drainSink()
                pendingPrompt().shouldNotBeNull().type shouldBe GREMessageType.SelectTargetsReq_695e
                selectTargets(listOf(ai.battlefield.iid("Raging Goblin")))
                pendingPrompt().shouldNotBeNull().type shouldBe GREMessageType.ActionsAvailableReq_695e
                game()
                    .stack
                    .first()
                    .sourceCard.name shouldBe "Shock"
            }
            withHarness(MatchFlowHarness()) {
                castBears(holdPriority = null)
                game().stack.isEmpty.shouldBeTrue()
                human.battlefield.card("Grizzly Bears").shouldNotBeNull()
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

private val SUPPLIED_WATERBEND_PUZZLE =
    """
    [metadata]
    Name:Supplied Waterbend Payment
    Goal:Win
    Turns:2
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Ruinous Waterbending
    humanbattlefield=Swamp;Swamp;Swamp;Coral Merfolk;Grizzly Bears;Sol Ring;Manalith
    humanlibrary=Swamp;Swamp;Swamp
    ailibrary=Mountain;Mountain;Mountain
    """.trimIndent()

private val SUPPLIED_HOLD_PUZZLE =
    """
    [metadata]
    Name:Supplied Hold Priority
    Goal:Win
    Turns:2
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Grizzly Bears;Forest
    humanbattlefield=Forest;Forest
    humanlibrary=Forest;Forest
    ailibrary=Mountain;Mountain
    """.trimIndent()

private val SUPPLIED_HOLD_TARGET_PUZZLE =
    """
    [metadata]
    Name:Supplied Hold Priority With A Target
    Goal:Win
    Turns:2
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Shock;Mountain
    humanbattlefield=Mountain
    humanlibrary=Mountain;Mountain
    aibattlefield=Raging Goblin
    ailibrary=Mountain;Mountain
    """.trimIndent()

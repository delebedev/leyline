package leyline.copilot

import forge.game.zone.ZoneType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.SimClientTag
import leyline.bridge.types.SeatId
import leyline.testkit.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.Attacker
import wotc.mtgo.gre.external.messaging.Messages.BlockWarning
import wotc.mtgo.gre.external.messaging.Messages.BlockWarningType
import wotc.mtgo.gre.external.messaging.Messages.Blocker
import wotc.mtgo.gre.external.messaging.Messages.ChooseStartingPlayerReq
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.DamageRecType
import wotc.mtgo.gre.external.messaging.Messages.DamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.DeclareAttackersReq
import wotc.mtgo.gre.external.messaging.Messages.DeclareBlockersReq
import wotc.mtgo.gre.external.messaging.Messages.DistributionReq
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.MulliganReq
import wotc.mtgo.gre.external.messaging.Messages.NumericInputReq
import wotc.mtgo.gre.external.messaging.Messages.OrderReq
import wotc.mtgo.gre.external.messaging.Messages.ReplacementEffect
import wotc.mtgo.gre.external.messaging.Messages.SearchReq
import wotc.mtgo.gre.external.messaging.Messages.SelectAction
import wotc.mtgo.gre.external.messaging.Messages.SelectNReq
import wotc.mtgo.gre.external.messaging.Messages.SelectReplacementReq
import wotc.mtgo.gre.external.messaging.Messages.SelectTargetsReq
import wotc.mtgo.gre.external.messaging.Messages.SelectionListType
import wotc.mtgo.gre.external.messaging.Messages.StaticList
import wotc.mtgo.gre.external.messaging.Messages.Target
import wotc.mtgo.gre.external.messaging.Messages.TargetSelection
import wotc.mtgo.gre.external.messaging.Messages.TeamType

/**
 * Drives the copilot proposal surface with a live Forge game and authored
 * prompts: the service consults the Forge-AI brain through the extracted
 * policy and the GameBridge, so this pins the whole chain
 * bridge → ForgeAiPolicy → SimDecision → CopilotProposalRealizer → CopilotProposal.
 */
@Suppress("MissingAssertSoftly", "TierPlacementCheck")
class CopilotProposalServiceTest :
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

        fun CopilotProposal.decodedResponses(): List<ClientToGREMessage> =
            responses.map { hex ->
                ClientToGREMessage.parseFrom(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
            }

        test("proposes play_land for the opening land-drop AAR against a live game") {
            val harness = MatchFlowHarness(seed = 42L, deckList = "60 Forest")
            harness.connectAndKeep()

            // The opening main-phase AAR offers a land play; the AI should take it.
            val landAar =
                harness.allMessages.lastOrNull { m ->
                    m.type == GREMessageType.ActionsAvailableReq_695e &&
                        m.actionsAvailableReq.actionsList.any { it.actionType == ActionType.Play_add3 }
                }
            landAar.shouldNotBeNull()

            val service = CopilotProposalService(harness.bridge, SeatId(1))
            val proposal = service.propose(landAar)

            proposal.intent shouldBe "play_land"
            val card = proposal.card.shouldNotBeNull()
            card.name shouldBe "Forest"
            proposal.responseIds shouldContain card.instanceId
            proposal.responses.size shouldBe 1
            proposal.promptKey shouldBe "${landAar.gameStateId}:${landAar.msgId}"
            proposal.gameStateId shouldBe landAar.gameStateId
            proposal.respId shouldBe landAar.msgId
        }

        test("null pending prompt yields an unrealizable proposal, never an error") {
            val harness = MatchFlowHarness(seed = 7L, deckList = "60 Forest")
            harness.connectAndKeep()

            val proposal = CopilotProposalService(harness.bridge, SeatId(1)).propose(null)

            proposal.intent shouldBe "unrealizable"
            proposal.reason shouldBe "no pending prompt for seat 1"
            proposal.promptType shouldBe GREMessageType.PromptReq.name
            proposal.promptKey shouldBe null
            proposal.gameStateId shouldBe null
            proposal.respId shouldBe null
            proposal.responses shouldBe emptyList()
        }

        test("ordinary prompt proposals retain decisions and response correlation") {
            val harness = MatchFlowHarness(seed = 7L, deckList = "60 Forest")
            harness.connectAndKeep()
            val service = CopilotProposalService(harness.bridge, SeatId(2))
            val cases =
                listOf(
                    Triple(
                        prompt(GREMessageType.MulliganReq_aa0d) { setMulliganReq(MulliganReq.getDefaultInstance()) },
                        "keep_hand",
                        emptyList(),
                    ),
                    Triple(
                        prompt(GREMessageType.OrderReq_695e) { setOrderReq(OrderReq.newBuilder().addIds(812).addIds(807)) },
                        "order",
                        listOf(812, 807),
                    ),
                    Triple(
                        prompt(GREMessageType.SearchReq_695e) {
                            setSearchReq(
                                SearchReq
                                    .newBuilder()
                                    .setMinFind(1)
                                    .setMaxFind(1)
                                    .addItemsSought(812)
                                    .addItemsSought(807),
                            )
                        },
                        "search",
                        listOf(812),
                    ),
                    Triple(
                        prompt(GREMessageType.NumericInputReq_695e) {
                            setNumericInputReq(NumericInputReq.newBuilder().setMinValue(5).setMaxValue(5))
                        },
                        "numeric",
                        listOf(5),
                    ),
                )
            val responseTypes =
                listOf(
                    ClientMessageType.MulliganResp_097b,
                    ClientMessageType.OrderResp_097b,
                    ClientMessageType.SearchResp_097b,
                    ClientMessageType.NumericInputResp_097b,
                )

            cases.zip(responseTypes).forEach { (case, responseType) ->
                val (request, intent, ids) = case
                val proposal = service.propose(request)
                proposal.intent shouldBe intent
                proposal.responseIds shouldBe ids
                proposal.reason shouldBe null
                proposal.promptType shouldBe request.type.name
                proposal.seat shouldBe 2
                proposal.promptKey shouldBe "17:29"
                proposal.gameStateId shouldBe 17
                proposal.respId shouldBe 29
                val response = proposal.decodedResponses().single()
                response.type shouldBe responseType
                response.gameStateId shouldBe 17
                response.respId shouldBe 29
                response.systemSeatId shouldBe 2
            }
            service
                .propose(cases[1].first)
                .decodedResponses()
                .single()
                .orderResp.idsList shouldBe listOf(812, 807)
            service
                .propose(cases[2].first)
                .decodedResponses()
                .single()
                .searchResp.itemsFoundList shouldBe listOf(812)
            service
                .propose(cases[3].first)
                .decodedResponses()
                .single()
                .numericInputResp.numericInputValue shouldBe 5
        }

        test("replacement proposal echoes the complete first offered row") {
            val harness = MatchFlowHarness(seed = 7L, deckList = "60 Forest")
            harness.connectAndKeep()
            val first =
                ReplacementEffect
                    .newBuilder()
                    .setObjectInstance(812)
                    .setAffectedObject(807)
                    .setReplacementEffectId(9000)
                    .build()
            val second = first.toBuilder().setReplacementEffectId(9001).build()
            val request =
                prompt(GREMessageType.SelectReplacementReq_695e) {
                    setSelectReplacementReq(SelectReplacementReq.newBuilder().addReplacements(first).addReplacements(second))
                }

            val proposal = CopilotProposalService(harness.bridge, SeatId(1)).propose(request)

            proposal.intent shouldBe "select_replacement"
            proposal.replacementEffectId shouldBe 9000
            proposal
                .decodedResponses()
                .single()
                .selectReplacementResp.replacement shouldBe first
        }

        test("unsupported prompts preserve exact diagnostics and correlation without responses") {
            val harness = MatchFlowHarness(seed = 7L, deckList = "60 Forest")
            harness.connectAndKeep()
            val service = CopilotProposalService(harness.bridge, SeatId(2))

            for (type in listOf(GREMessageType.None_aa0d, GREMessageType.PromptReq)) {
                val proposal = service.propose(prompt(type))
                proposal.intent shouldBe "unrealizable"
                proposal.reason shouldBe "prompt type $type has no copilot decoder"
                proposal.promptType shouldBe type.name
                proposal.seat shouldBe 2
                proposal.promptKey shouldBe "17:29"
                proposal.gameStateId shouldBe 17
                proposal.respId shouldBe 29
                proposal.responses shouldBe emptyList()
            }
        }

        test("invalid ordinary prompt remains an advisor failure rather than unsupported") {
            val harness = MatchFlowHarness(seed = 7L, deckList = "60 Forest")
            harness.connectAndKeep()

            val proposal = CopilotProposalService(harness.bridge, SeatId(1)).propose(prompt(GREMessageType.OrderReq_695e))

            proposal.intent shouldBe "unrealizable"
            proposal.reason shouldBe
                "advisor unavailable: NoForgeChoice: prompt-derived decision did not validate against its legal response domain"
            proposal.promptKey shouldBe "17:29"
            proposal.responses shouldBe emptyList()
        }

        test("Copilot distributes a non-forced total even when the advisor declines it") {
            val harness = MatchFlowHarness(seed = 7L, deckList = "60 Forest")
            harness.connectAndKeep()
            val request =
                prompt(GREMessageType.DistributionReq_695e) {
                    setDistributionReq(
                        DistributionReq
                            .newBuilder()
                            .setMinAmount(7)
                            .setMaxAmount(7)
                            .setMinPerTarget(1)
                            .addTargetIds(812)
                            .addTargetIds(807),
                    )
                }
            val advisor = PromptDecisionAdvisor(ForgeAiPolicy({ harness.bridge }, SeatId(2)))
            advisor.decide(request).shouldBeInstanceOf<PromptDecisionResult.Unavailable>().reason shouldBe
                PromptUnavailableReason.UnsupportedPrompt

            val proposal = CopilotProposalService(harness.bridge, SeatId(2)).propose(request)

            proposal.intent shouldBe "distribute"
            proposal.distribution shouldBe listOf(DistributionAmount(812, 6), DistributionAmount(807, 1))
            proposal.responseIds shouldBe listOf(812, 807)
            proposal.promptKey shouldBe "17:29"
            val response = proposal.decodedResponses().single()
            response.distributionResp.distributionsList.map { it.instanceId to it.amount } shouldBe listOf(812 to 6, 807 to 1)
            response.gameStateId shouldBe 17
            response.respId shouldBe 29
            response.systemSeatId shouldBe 2
        }

        test("starting-player prompt chooses the requesting seat") {
            val harness = MatchFlowHarness(seed = 7L, deckList = "60 Forest")
            harness.connectAndKeep()
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.ChooseStartingPlayerReq_695e)
                    .setGameStateId(1)
                    .setMsgId(5)
                    .setChooseStartingPlayerReq(
                        ChooseStartingPlayerReq
                            .newBuilder()
                            .setTeamType(TeamType.Individual)
                            .addSystemSeatIds(1)
                            .addSystemSeatIds(2),
                    ).build()

            val proposal = CopilotProposalService(harness.bridge, SeatId(2)).propose(prompt)

            proposal.intent shouldBe "choose_starting_player"
            proposal.promptKey shouldBe "1:5"
            proposal.gameStateId shouldBe 1
            proposal.respId shouldBe 5
            val response = proposal.decodedResponses().single()
            response.type shouldBe ClientMessageType.ChooseStartingPlayerResp_097b
            response.chooseStartingPlayerResp.systemSeatId shouldBe 2
            response.systemSeatId shouldBe 2
            response.gameStateId shouldBe 1
            response.respId shouldBe 5
        }

        test("supplied cast and target realize the same responses as the equivalent decision") {
            val harness = MatchFlowHarness()
            harness.connectAndKeepPuzzleText(SUPPLIED_CAST_TARGET_PUZZLE)
            val game = harness.bridge.getGame()!!

            fun iid(name: String) =
                harness.bridge.instanceId(
                    (game.getCardsIn(ZoneType.Hand) + game.getCardsIn(ZoneType.Battlefield)).first { it.name == name },
                )
            val shock = iid("Shock")
            val goblin = iid("Raging Goblin")

            val aar = harness.pendingPrompt().shouldNotBeNull()
            aar.type shouldBe GREMessageType.ActionsAvailableReq_695e
            val offeredCast = aar.actionsAvailableReq.actionsList.single { it.instanceId == shock && it.actionType == ActionType.Cast }
            val cast = harness.matchSession().copilotRealize(SuppliedDecision(intent = "cast", card = shock))
            val castExpected =
                CopilotProposalRealizer.realize(
                    SimDecision.PerformAction(offeredCast),
                    aar.type,
                    1,
                    gsId = aar.gameStateId,
                    respId = aar.msgId,
                )
            cast.intent shouldBe "cast"
            cast.card.shouldNotBeNull().name shouldBe "Shock"
            cast.responses shouldBe castExpected.responses
            cast.promptKey shouldBe "${aar.gameStateId}:${aar.msgId}"

            harness.castSpellByName("Shock").shouldBeTrue()
            val targets = harness.pendingPrompt().shouldNotBeNull()
            targets.type shouldBe GREMessageType.SelectTargetsReq_695e
            val targetIdx =
                targets.selectTargetsReq.targetsList
                    .single()
                    .targetIdx
            val target = harness.matchSession().copilotRealize(SuppliedDecision(intent = "target", targets = listOf(goblin)))
            val targetExpected =
                CopilotProposalRealizer.realize(
                    SimDecision.SelectTargets(mapOf(targetIdx to listOf(goblin))),
                    targets.type,
                    1,
                    gsId = targets.gameStateId,
                    respId = targets.msgId,
                )
            target.intent shouldBe "target"
            target.targets.single().name shouldBe "Raging Goblin"
            target.responses shouldBe targetExpected.responses
            target.promptKey shouldBe "${targets.gameStateId}:${targets.msgId}"
            target.gameStateId shouldBe targets.gameStateId
            target.respId shouldBe targets.msgId
        }

        test("inexpressible supplied decisions are unrealizable with the missing piece and no responses") {
            val harness = MatchFlowHarness()
            harness.connectAndKeepPuzzleText(SUPPLIED_CAST_TARGET_PUZZLE)
            val service = CopilotProposalService(harness.bridge, SeatId(1))
            val aar = harness.pendingPrompt().shouldNotBeNull()
            val cases =
                mapOf(
                    SuppliedDecision(intent = "assign_damage") to
                        "assign_damage needs per-recipient damage assignments with their bounds, " +
                        "which the decision vocabulary does not carry",
                    SuppliedDecision(intent = "cast") to "cast needs card",
                    SuppliedDecision(intent = "cast", card = 999_999) to "prompt offers no cast action for card 999999",
                    SuppliedDecision(intent = "target", targets = listOf(1)) to
                        "target answers SelectTargetsReq_695e, not ActionsAvailableReq_695e",
                    SuppliedDecision(intent = "dance") to "intent 'dance' has no supplied-decision mapping",
                )

            cases.forEach { (supplied, reason) ->
                val proposal = service.realize(aar, supplied)
                proposal.intent shouldBe "unrealizable"
                proposal.reason shouldBe reason
                proposal.responses shouldBe emptyList()
                proposal.promptKey shouldBe "${aar.gameStateId}:${aar.msgId}"
            }
            service.realize(null, SuppliedDecision(intent = "pass")).reason shouldBe "no pending prompt for seat 1"
        }

        test("supplied intents answer only their own prompt types") {
            val harness = MatchFlowHarness(seed = 7L, deckList = "60 Forest")
            harness.connectAndKeep()
            val service = CopilotProposalService(harness.bridge, SeatId(1))
            val aar = prompt(GREMessageType.ActionsAvailableReq_695e)
            val expected =
                mapOf(
                    "keep_hand" to "MulliganReq_aa0d",
                    "select_n" to "SelectNreq",
                    "pay_cost" to "PayCostsReq_695e",
                    "auto_tap" to "PayCostsReq_695e",
                    "order" to "OrderReq_695e",
                    "search" to "SearchReq_695e or SearchFromGroupsReq_695e",
                    "modal" to "CastingTimeOptionsReq_695e",
                    "mana_type" to "CastingTimeOptionsReq_695e",
                    "optional_cost" to "CastingTimeOptionsReq_695e",
                    "alternate_cost" to "CastingTimeOptionsReq_695e",
                    "numeric" to "NumericInputReq_695e or CastingTimeOptionsReq_695e",
                    "optional_action" to "OptionalActionMessage_695e",
                    "distribute" to "DistributionReq_695e",
                )

            expected.forEach { (intent, accepted) ->
                val proposal = service.realize(aar, SuppliedDecision(intent = intent))
                proposal.intent shouldBe "unrealizable"
                proposal.reason shouldBe "$intent answers $accepted, not ActionsAvailableReq_695e"
                proposal.responses shouldBe emptyList()
            }
        }

        test("supplied target and combat ids the prompt does not offer are refused") {
            val harness = MatchFlowHarness(seed = 7L, deckList = "60 Forest")
            harness.connectAndKeep()
            val service = CopilotProposalService(harness.bridge, SeatId(1))
            val targets =
                prompt(GREMessageType.SelectTargetsReq_695e) {
                    setSelectTargetsReq(
                        SelectTargetsReq.newBuilder().addTargets(
                            TargetSelection
                                .newBuilder()
                                .setTargetIdx(1)
                                .setMinTargets(1)
                                .setMaxTargets(1)
                                .addTargets(Target.newBuilder().setTargetInstanceId(300).setLegalAction(SelectAction.Select_a1ad)),
                        ),
                    )
                }
            val attackers =
                prompt(GREMessageType.DeclareAttackersReq_695e) {
                    setDeclareAttackersReq(
                        DeclareAttackersReq.newBuilder().addQualifiedAttackers(Attacker.newBuilder().setAttackerInstanceId(100)),
                    )
                }

            fun blockers(committed: Boolean) =
                prompt(GREMessageType.DeclareBlockersReq_695e) {
                    setDeclareBlockersReq(
                        DeclareBlockersReq.newBuilder().addBlockers(
                            Blocker
                                .newBuilder()
                                .setBlockerInstanceId(200)
                                .addAttackerInstanceIds(100)
                                .apply { if (committed) addSelectedAttackerInstanceIds(100) },
                        ),
                    )
                }

            val cases =
                listOf(
                    Triple(
                        targets,
                        SuppliedDecision(intent = "target", targetGroups = mapOf("2" to listOf(300))),
                        "prompt has no target group [2]",
                    ),
                    Triple(
                        targets,
                        SuppliedDecision(intent = "target", targets = listOf(999)),
                        "supplied targets are not legal for this prompt's target groups",
                    ),
                    Triple(
                        targets,
                        SuppliedDecision(intent = "target", targets = listOf(300), targetGroups = mapOf("1" to listOf(300))),
                        "target takes targets or targetGroups, not both",
                    ),
                    Triple(
                        attackers,
                        SuppliedDecision(intent = "attack", targets = listOf(100, 999)),
                        "prompt does not qualify attackers [999]",
                    ),
                    Triple(
                        blockers(committed = false),
                        SuppliedDecision(intent = "block", blocks = listOf(SuppliedBlock(200, 101))),
                        "prompt does not offer blocks {200=101}",
                    ),
                    Triple(
                        blockers(committed = true),
                        SuppliedDecision(intent = "block"),
                        "supplied no blocks but the prompt has committed blocks {200=100}",
                    ),
                )
            cases.forEach { (request, supplied, reason) ->
                val proposal = service.realize(request, supplied)
                proposal.intent shouldBe "unrealizable"
                proposal.reason shouldBe reason
                proposal.responses shouldBe emptyList()
            }

            service.realize(targets, SuppliedDecision(intent = "target", targets = listOf(300))).intent shouldBe "target"
            service.realize(attackers, SuppliedDecision(intent = "attack", targets = listOf(100))).intent shouldBe "attack"
            val repeated = listOf(SuppliedBlock(200, 100), SuppliedBlock(200, 100))
            service.realize(blockers(committed = false), SuppliedDecision(intent = "block", blocks = repeated)).intent shouldBe "block"
            service.realize(blockers(committed = true), SuppliedDecision(intent = "block", blocks = repeated)).intent shouldBe
                "submit_blockers"
        }

        test("attack proposals declare a creature the prompt says must attack whatever the plan leaves out") {
            // protocol: DeclareAttackersReq. The consult game holds no creature, so the AI's own plan is empty.
            val harness = MatchFlowHarness(seed = 42L, deckList = "60 Forest")
            harness.connectAndKeep()
            val opponent = DamageRecipient.newBuilder().setType(DamageRecType.Player_a0e5).setPlayerSystemSeatId(2)
            val request =
                prompt(GREMessageType.DeclareAttackersReq_695e) {
                    addSystemSeatIds(1)
                    setDeclareAttackersReq(
                        DeclareAttackersReq
                            .newBuilder()
                            .addAttackers(
                                Attacker
                                    .newBuilder()
                                    .setAttackerInstanceId(510)
                                    .addLegalDamageRecipients(opponent)
                                    .setMustAttack(true),
                            ).setHasRequirements(true)
                            .addQualifiedAttackers(Attacker.newBuilder().setAttackerInstanceId(511).addLegalDamageRecipients(opponent))
                            .addQualifiedAttackers(Attacker.newBuilder().setAttackerInstanceId(510).addLegalDamageRecipients(opponent)),
                    )
                }

            fun CopilotProposal.declared(): List<Int> {
                intent shouldBe "attack"
                val response = decodedResponses().single()
                response.type shouldBe ClientMessageType.DeclareAttackersResp_097b
                return response.declareAttackersResp.selectedAttackersList.map { it.attackerInstanceId }
            }

            val service = CopilotProposalService(harness.bridge, SeatId(1))
            service.propose(request).declared() shouldBe listOf(510)
            service.realize(request, SuppliedDecision(intent = "attack", targets = listOf(511))).declared() shouldBe listOf(510)
            // No Forge player sits in seat 3, so the advisor has no choice to offer.
            CopilotProposalService(harness.bridge, SeatId(3)).propose(request).declared() shouldBe listOf(510)
        }

        test("block proposals declare a block the prompt requires whatever the plan leaves out") {
            // The consult game holds no creature, so the AI's own plan is empty.
            val harness = MatchFlowHarness(seed = 42L, deckList = "60 Forest")
            harness.connectAndKeep()

            fun request(committed: Boolean) =
                prompt(GREMessageType.DeclareBlockersReq_695e) {
                    addSystemSeatIds(1)
                    setDeclareBlockersReq(
                        DeclareBlockersReq
                            .newBuilder()
                            .addBlockers(
                                Blocker
                                    .newBuilder()
                                    .setBlockerInstanceId(381)
                                    .setMaxAttackers(1)
                                    .setMustBlock(true)
                                    .apply { if (committed) addSelectedAttackerInstanceIds(397) else addAttackerInstanceIds(397) },
                            ).addBlockers(
                                Blocker
                                    .newBuilder()
                                    .setBlockerInstanceId(382)
                                    .setMaxAttackers(1)
                                    .addAttackerInstanceIds(397),
                            ).setHasRequirements(true)
                            .apply {
                                if (!committed) {
                                    addBlockWarnings(
                                        BlockWarning
                                            .newBuilder()
                                            .setInstanceId(
                                                397,
                                            ).setType(BlockWarningType.MustBeBlocked)
                                            .setWarningPromptId(121),
                                    )
                                }
                            },
                    )
                }

            fun CopilotProposal.declared(): Map<Int, Int> {
                intent shouldBe "block"
                val response = decodedResponses().single()
                response.type shouldBe ClientMessageType.DeclareBlockersResp_097b
                return response.declareBlockersResp.selectedBlockersList.associate {
                    it.blockerInstanceId to it.selectedAttackerInstanceIdsList.single()
                }
            }

            val service = CopilotProposalService(harness.bridge, SeatId(1))
            service.propose(request(committed = false)).declared() shouldBe mapOf(381 to 397)
            service.realize(request(committed = false), SuppliedDecision(intent = "block")).declared() shouldBe mapOf(381 to 397)
            // No Forge player sits in seat 3, so the advisor has no choice to offer.
            CopilotProposalService(harness.bridge, SeatId(3)).propose(request(committed = false)).declared() shouldBe mapOf(381 to 397)

            service.propose(request(committed = true)).intent shouldBe "submit_blockers"
            service.realize(request(committed = true), SuppliedDecision(intent = "block")).intent shouldBe "block"
            service
                .realize(request(committed = true), SuppliedDecision(intent = "block", blocks = listOf(SuppliedBlock(381, 397))))
                .intent shouldBe "submit_blockers"
            // A supplied block beside a committed required block is still declared.
            service
                .realize(request(committed = true), SuppliedDecision(intent = "block", blocks = listOf(SuppliedBlock(382, 397))))
                .declared() shouldBe mapOf(382 to 397)
            // A supplied submit declares the required block first.
            service.realize(request(committed = false), SuppliedDecision(intent = "submit_blockers")).declared() shouldBe mapOf(381 to 397)
        }

        test("block proposals do not submit while a requirement they cannot meet stands") {
            val harness = MatchFlowHarness(seed = 42L, deckList = "60 Forest")
            harness.connectAndKeep()

            // 381 has blocked another attacker; no undeclared row may block 397, which must be blocked.
            val unmetWarning =
                prompt(GREMessageType.DeclareBlockersReq_695e) {
                    addSystemSeatIds(1)
                    setDeclareBlockersReq(
                        DeclareBlockersReq
                            .newBuilder()
                            .addBlockers(
                                Blocker
                                    .newBuilder()
                                    .setBlockerInstanceId(381)
                                    .setMaxAttackers(1)
                                    .addSelectedAttackerInstanceIds(398),
                            ).setHasRequirements(true)
                            .addBlockWarnings(BlockWarning.newBuilder().setInstanceId(397).setType(BlockWarningType.MustBeBlocked)),
                    )
                }
            // The same with 397 a lure, which 381 itself owes a block.
            val unmetLure = unmetWarning.toBuilder()
            unmetLure.declareBlockersReqBuilder.getBlockersBuilder(0).mustBlock = true
            unmetLure.declareBlockersReqBuilder.getBlockWarningsBuilder(0).type = BlockWarningType.MustBeBlockedByAll
            unmetLure.declareBlockersReqBuilder
                .addBlockWarningsBuilder()
                .setInstanceId(381)
                .type = BlockWarningType.MustBlock
            // A requirement the request names on no row, with a block already committed.
            val unnamed =
                prompt(GREMessageType.DeclareBlockersReq_695e) {
                    addSystemSeatIds(1)
                    setDeclareBlockersReq(
                        DeclareBlockersReq
                            .newBuilder()
                            .addBlockers(
                                Blocker
                                    .newBuilder()
                                    .setBlockerInstanceId(381)
                                    .setMaxAttackers(1)
                                    .addSelectedAttackerInstanceIds(398),
                            ).setHasRequirements(true),
                    )
                }

            CopilotProposalService(harness.bridge, SeatId(1)).propose(unmetWarning).intent shouldBe "unrealizable"
            CopilotProposalService(harness.bridge, SeatId(1)).propose(unmetLure.build()).intent shouldBe "unrealizable"
            CopilotProposalService(harness.bridge, SeatId(1))
                .realize(unmetLure.build(), SuppliedDecision(intent = "block"))
                .intent shouldBe "unrealizable"
            BlindDecisions.decide(unmetLure.build()) shouldBe null
            // No Forge player sits in seat 3, so the advisor has no choice to offer.
            CopilotProposalService(harness.bridge, SeatId(3)).propose(unnamed).intent shouldNotBe "submit_blockers"
        }

        test("supplied distribution refuses a repeated instance") {
            val harness = MatchFlowHarness(seed = 7L, deckList = "60 Forest")
            harness.connectAndKeep()
            val request = prompt(GREMessageType.DistributionReq_695e) { setDistributionReq(DistributionReq.newBuilder().addTargetIds(812)) }
            val supplied =
                SuppliedDecision(intent = "distribute", distribution = listOf(DistributionAmount(812, 1), DistributionAmount(812, 2)))

            val proposal = CopilotProposalService(harness.bridge, SeatId(1)).realize(request, supplied)

            proposal.reason shouldBe "distribute lists instance 812 more than once"
            proposal.responses shouldBe emptyList()
        }

        test("a colour choice named by the other seat's card leaves that card's live ability unchanged") {
            // protocol: SelectNReq. Brave the Elements' only spell is its colour choice, the ability the consult asks.
            val harness = MatchFlowHarness(seed = 42L, deckList = "60 Forest", opponentDeckList = "60 Brave the Elements")
            harness.connectAndKeep()
            val opponent = harness.bridge.getPlayer(SeatId(2)).shouldNotBeNull()
            val card = opponent.getCardsIn(ZoneType.Hand).first { it.name == "Brave the Elements" }
            val liveAbility = card.spellAbilities.first()
            liveAbility.activatingPlayer = opponent
            val request =
                prompt(GREMessageType.SelectNreq) {
                    addSystemSeatIds(1)
                    setPrompt(leyline.game.bundle.promptWithCardId(promptId = 1, cardId = harness.bridge.instanceId(card)))
                    setSelectNReq(
                        SelectNReq
                            .newBuilder()
                            .setMinSel(1)
                            .setMaxSel(1)
                            .setListType(SelectionListType.Static)
                            .setStaticList(StaticList.Colors),
                    )
                }

            val proposal = CopilotProposalService(harness.bridge, SeatId(1)).propose(request)

            proposal.intent shouldBe "select_n"
            liveAbility.activatingPlayer shouldBe opponent
        }
    })

private val SUPPLIED_CAST_TARGET_PUZZLE =
    """
    [metadata]
    Name:Supplied Cast And Target
    Goal:Win
    Turns:5
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Shock
    humanbattlefield=Mountain
    humanlibrary=Mountain
    aibattlefield=Raging Goblin
    ailibrary=Mountain
    """.trimIndent()

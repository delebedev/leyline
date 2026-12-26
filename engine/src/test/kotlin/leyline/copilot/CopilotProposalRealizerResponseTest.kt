package leyline.copilot

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import leyline.UnitTag
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.DamageRecType
import wotc.mtgo.gre.external.messaging.Messages.DamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.OrderingType
import wotc.mtgo.gre.external.messaging.Messages.ReplacementEffect
import wotc.mtgo.gre.external.messaging.Messages.TeamType

/**
 * Pins the injectable response bytes per decision. The combat cases guard the
 * two-round-trip contract: a `DeclareAttackers/BlockersResp` toggle answers the
 * current prompt, the engine echoes a fresh prompt, and a separate
 * `Submit…Req` — carrying that re-prompt's msgId in `respId` and its real
 * gsId — finalizes. Every message answers exactly one prompt.
 */
@Suppress("MissingAssertSoftly")
class CopilotProposalRealizerResponseTest :
    FunSpec({

        tags(UnitTag)

        test("ordered delivery messages are independently decodable JSON entries") {
            val entries =
                listOf(SimDecision.PassPriority, SimDecision.CancelAction).map { decision ->
                    CopilotProposalRealizer.realize(decision, GREMessageType.PromptReq, 1, gsId = 42, respId = 7).responses.single()
                }
            val proposal = CopilotProposal(intent = "pass", promptType = "ActionsAvailableReq", seat = 1, responses = entries)
            val responses =
                Json
                    .parseToJsonElement(Json.encodeToString(proposal))
                    .jsonObject
                    .getValue("responses")
                    .jsonArray
            responses.map { decodeSingle(it.jsonPrimitive.content).type } shouldBe
                listOf(ClientMessageType.PerformActionResp_097b, ClientMessageType.CancelActionReq_097b)
        }

        fun responseTo(
            decision: SimDecision,
            gsId: Int = 42,
            seat: Int = 1,
            respId: Int = 0,
        ) = CopilotProposalRealizer
            .realize(decision, GREMessageType.PromptReq, seat, gsId = gsId, respId = respId, opponentSeat = 2)
            .singleResponse()

        test("pass is a single PerformActionResp Pass tagged to the prompt gsId") {
            val msg = responseTo(SimDecision.PassPriority)
            msg.type shouldBe ClientMessageType.PerformActionResp_097b
            msg.gameStateId shouldBe 42
            msg
                .performActionResp.actionsList
                .single()
                .actionType shouldBe ActionType.Pass
        }

        test("cancel action is a lone CancelActionReq naming only the game state") {
            // Backs out an in-flight action the copilot cannot complete (e.g. a
            // PayCostsReq it cannot realize) so the game-loop unwinds to priority
            // instead of parking.
            val msg = responseTo(SimDecision.CancelAction, gsId = 88, respId = 231)
            assertSoftly(msg) {
                type shouldBe ClientMessageType.CancelActionReq_097b
                gameStateId shouldBe 88
                hasCancelActionReq() shouldBe true
                // protocol: PayCostsReq. A cancel that carries a respId is answered with IllegalRequest.
                respId shouldBe 0
                systemSeatId shouldBe 0
            }
        }

        test("declare attackers selection names the opponent as damage recipient") {
            val msg = responseTo(SimDecision.DeclareAttackers(listOf(263)), respId = 111)
            msg.type shouldBe ClientMessageType.DeclareAttackersResp_097b
            msg.gameStateId shouldBe 42
            msg.respId shouldBe 111
            val attacker = msg.declareAttackersResp.selectedAttackersList.single()
            attacker.attackerInstanceId shouldBe 263
            // The recipient is what commits the attack on the real host.
            attacker.selectedDamageRecipient.playerSystemSeatId shouldBe 2
        }

        test("an attack proposal preserves the chosen player and permanent in both delivery forms") {
            val player =
                DamageRecipient
                    .newBuilder()
                    .setType(DamageRecType.Player_a0e5)
                    .setPlayerSystemSeatId(4)
                    .build()
            val walker =
                DamageRecipient
                    .newBuilder()
                    .setType(DamageRecType.PlanesWalker)
                    .setPlaneswalkerInstanceId(506)
                    .build()
            val decision = SimDecision.DeclareAttackers(listOf(501, 502), mapOf(501 to player, 502 to walker))
            val proposal = CopilotProposalRealizer.realize(decision, GREMessageType.DeclareAttackersReq_695e, 1)
            proposal.attackRecipients shouldBe listOf(AttackRecipient(501, 4), AttackRecipient(502, 506))
            proposal
                .singleResponse()
                .declareAttackersResp.selectedAttackersList
                .associate { it.attackerInstanceId to it.selectedDamageRecipient } shouldBe decision.recipients
        }

        test("submit attackers answers the re-prompt with its msgId and real gsId") {
            val msg = responseTo(SimDecision.SubmitAttackers, gsId = 85, respId = 113)
            msg.type shouldBe ClientMessageType.SubmitAttackersReq
            msg.gameStateId shouldBe 85
            msg.respId shouldBe 113
        }

        test("declare blockers is a lone assignment toggle answering the prompt") {
            val msg = responseTo(SimDecision.DeclareBlockers(mapOf(10 to 20)), respId = 221)
            msg.type shouldBe ClientMessageType.DeclareBlockersResp_097b
            msg.respId shouldBe 221
            val blocker = msg.declareBlockersResp.selectedBlockersList.single()
            blocker.blockerInstanceId shouldBe 10
            blocker.selectedAttackerInstanceIdsList.single() shouldBe 20
        }

        test("undeclare blocker sends an empty-selection entry for that blocker") {
            val msg = responseTo(SimDecision.UndeclareBlocker(10), respId = 224)
            msg.type shouldBe ClientMessageType.DeclareBlockersResp_097b
            msg.respId shouldBe 224
            val blocker = msg.declareBlockersResp.selectedBlockersList.single()
            blocker.blockerInstanceId shouldBe 10
            blocker.selectedAttackerInstanceIdsCount shouldBe 0
        }

        test("submit blockers answers the pending prompt with its msgId and real gsId") {
            val msg = responseTo(SimDecision.SubmitBlockers, gsId = 90, respId = 226)
            msg.type shouldBe ClientMessageType.SubmitBlockersReq
            msg.gameStateId shouldBe 90
            msg.respId shouldBe 226
        }

        test("declare no blockers submits an empty selection against the current prompt") {
            val msg = responseTo(SimDecision.DeclareNoBlockers, respId = 200)
            msg.type shouldBe ClientMessageType.SubmitBlockersReq
            msg.gameStateId shouldBe 42
            msg.respId shouldBe 200
        }

        test("select-n serializes the chosen instance ids") {
            val msg = responseTo(SimDecision.SelectN(listOf(5, 9)))
            msg.type shouldBe ClientMessageType.SelectNresp
            msg.selectNResp.idsList shouldBe listOf(5, 9)
        }

        test("the automatic trigger order serializes ids=[0] with its ordering type") {
            val msg = responseTo(DefaultDecisions.automaticTriggerOrder)
            assertSoftly {
                msg.type shouldBe ClientMessageType.SelectNresp
                msg.selectNResp.idsList shouldBe listOf(0)
                msg.selectNResp.useArbitrary shouldBe OrderingType.OrderArbitraryOnce
            }
        }

        test("modal choose-one serializes the picked grpIds as a CastingTimeOptions modal") {
            val msg = responseTo(SimDecision.ModalChoice(ctoId = 3, selectedGrpIds = listOf(101, 202)))
            msg.type shouldBe ClientMessageType.CastingTimeOptionsResp_097b
            msg.castingTimeOptionsResp.castingTimeOptionResp.ctoId shouldBe 3
            msg
                .castingTimeOptionsResp.castingTimeOptionResp.chooseModalResp.grpIdsList shouldBe listOf(101, 202)
        }

        test("select targets is a Select-marked pick carrying the group targetIdx") {
            val msg = responseTo(SimDecision.SelectTargets(mapOf(1 to listOf(282))), respId = 93)
            msg.type shouldBe ClientMessageType.SelectTargetsResp_097b
            msg.respId shouldBe 93
            msg.selectTargetsResp.target.targetIdx shouldBe 1
            val t =
                msg
                    .selectTargetsResp.target.targetsList
                    .single()
            t.targetInstanceId shouldBe 282
            t.legalAction shouldBe wotc.mtgo.gre.external.messaging.Messages.SelectAction.Select_a1ad
        }

        test("unselect targets marks the pick Unselect") {
            val msg = responseTo(SimDecision.UnselectTargets(mapOf(0 to listOf(283))), respId = 94)
            msg.type shouldBe ClientMessageType.SelectTargetsResp_097b
            val t =
                msg
                    .selectTargetsResp.target.targetsList
                    .single()
            t.targetInstanceId shouldBe 283
            t.legalAction shouldBe wotc.mtgo.gre.external.messaging.Messages.SelectAction.Unselect
        }

        test("submit targets answers the re-prompt with its msgId and real gsId") {
            val msg = responseTo(SimDecision.SubmitTargets, gsId = 88, respId = 95)
            msg.type shouldBe ClientMessageType.SubmitTargetsReq
            msg.gameStateId shouldBe 88
            msg.respId shouldBe 95
        }

        test("keep hand answers the mulligan with AcceptHand") {
            val msg = responseTo(SimDecision.KeepHand, respId = 3)
            msg.type shouldBe ClientMessageType.MulliganResp_097b
            msg.respId shouldBe 3
            msg.mulliganResp.decision shouldBe
                wotc.mtgo.gre.external.messaging.Messages.MulliganOption.AcceptHand
        }

        test("starting-player response chooses the requesting seat") {
            val msg =
                CopilotProposalRealizer
                    .chooseStartingPlayer(GREMessageType.ChooseStartingPlayerReq_695e, seat = 2, gsId = 1, respId = 5)
                    .singleResponse()
            msg.type shouldBe ClientMessageType.ChooseStartingPlayerResp_097b
            msg.gameStateId shouldBe 1
            msg.respId shouldBe 5
            msg.chooseStartingPlayerResp.teamType shouldBe TeamType.Individual
            msg.chooseStartingPlayerResp.systemSeatId shouldBe 2
            msg.chooseStartingPlayerResp.teamId shouldBe 2
        }

        test("auto-tap payment confirms the offered solution by index") {
            val msg = responseTo(SimDecision.AutoTapPayment(0), respId = 125)
            msg.type shouldBe ClientMessageType.PerformAutoTapActionsResp_097b
            msg.respId shouldBe 125
            msg.performAutoTapActionsResp.index shouldBe 0
        }

        test("grouped search echoes one group row with selected ids") {
            val msg = responseTo(SimDecision.GroupedSearch(groupId = 5004, itemsFound = listOf(105), maxSelect = 1), respId = 77)
            msg.type shouldBe ClientMessageType.SearchFromGroupsResp_097b
            msg.respId shouldBe 77
            msg.gameStateId shouldBe 42
            val group =
                msg
                    .searchFromGroupsResp.groupsList
                    .single()
            group.groupId shouldBe 5004
            group.maxSelect shouldBe 1
            group.idsList shouldBe listOf(105)
        }

        test("grouped search across groups echoes one row per group in order") {
            val decision =
                SimDecision.GroupedSearchAcrossGroups(
                    listOf(SimDecision.GroupedSearch(5005, listOf(369), 1), SimDecision.GroupedSearch(5006, listOf(351), 1)),
                )
            val response = responseTo(decision, respId = 77)
            response.type shouldBe ClientMessageType.SearchFromGroupsResp_097b
            response.respId shouldBe 77
            response.searchFromGroupsResp.groupsList.map { Triple(it.groupId, it.idsList, it.maxSelect) } shouldBe
                listOf(Triple(5005, listOf(369), 1), Triple(5006, listOf(351), 1))
        }

        test("grouped search finding nothing sends a response with no groups") {
            assertSoftly(responseTo(SimDecision.GroupedSearchFindNothing, respId = 77)) {
                type shouldBe ClientMessageType.SearchFromGroupsResp_097b
                respId shouldBe 77
                gameStateId shouldBe 42
                hasSearchFromGroupsResp() shouldBe true
                searchFromGroupsResp.groupsCount shouldBe 0
            }
        }

        test("replacement preserves the selected row and request-local identity") {
            val row =
                ReplacementEffect
                    .newBuilder()
                    .setObjectInstance(7)
                    .setAffectedObject(7)
                    .setUniqueAbilityId(101)
                    .setAbilityGrpId(202)
                    .setReplacementEffectId(9000)
                    .build()
            val proposal =
                CopilotProposalRealizer.realize(
                    SimDecision.SelectReplacement(row),
                    GREMessageType.SelectReplacementReq_695e,
                    1,
                    gsId = 44,
                    respId = 78,
                )
            proposal.intent shouldBe "select_replacement"
            proposal.replacementEffectId shouldBe 9000
            val msg = proposal.singleResponse()
            msg.type shouldBe ClientMessageType.SelectReplacementResp_097b
            msg.gameStateId shouldBe 44
            msg.respId shouldBe 78
            msg.selectReplacementResp.replacement shouldBe row
        }

        test("optional cost decline sends the Done option by type (no ctoId)") {
            val msg = responseTo(SimDecision.OptionalCost.DECLINE, respId = 803)
            msg.type shouldBe ClientMessageType.CastingTimeOptionsResp_097b
            val cto = msg.castingTimeOptionsResp.castingTimeOptionResp
            cto.castingTimeOptionType shouldBe CastingTimeOptionType.Done
            cto.ctoId shouldBe 0
        }

        test("optional cost accept carries the ctoId and repeats the row's type") {
            // protocol: CastingTimeOptionsReq.resp-cost-type
            SimDecision.OptionalCost.TYPES.forEach { type ->
                val cto = responseTo(SimDecision.OptionalCost(2, type)).castingTimeOptionsResp.castingTimeOptionResp
                cto.ctoId shouldBe 2
                cto.castingTimeOptionType shouldBe type
            }
        }

        test("an optional cost on a row of another family is unrealizable") {
            val p =
                CopilotProposalRealizer.realize(
                    SimDecision.OptionalCost(2, CastingTimeOptionType.ChooseOrCost),
                    GREMessageType.CastingTimeOptionsReq_695e,
                    seat = 1,
                )
            p.intent shouldBe "unrealizable"
            p.responses.shouldBeEmpty()
        }

        test("an alternate cost names its ChooseOrCost row and the chosen branch") {
            // protocol: CastingTimeOptionsReq.resp-branch
            val cto = responseTo(SimDecision.AlternateCost(ctoId = 2, optionIndex = 1)).castingTimeOptionsResp.castingTimeOptionResp
            assertSoftly {
                cto.castingTimeOptionType shouldBe CastingTimeOptionType.ChooseOrCost
                cto.ctoId shouldBe 2
                cto.selectNResp.idsList shouldBe listOf(1)
            }
        }

        test("numeric input serializes the chosen value") {
            val msg = responseTo(SimDecision.NumericInput(3))
            msg.type shouldBe ClientMessageType.NumericInputResp_097b
            msg.numericInputResp.numericInputValue shouldBe 3
        }

        test("casting-time X serializes inside the casting option response") {
            val msg = responseTo(SimDecision.CastingTimeX(ctoId = 2, value = 4))
            msg.type shouldBe ClientMessageType.CastingTimeOptionsResp_097b
            val cto = msg.castingTimeOptionsResp.castingTimeOptionResp
            cto.ctoId shouldBe 2
            cto.castingTimeOptionType shouldBe wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType.ChooseX_a7b4
            cto.numericInputResp.numericInputValue shouldBe 4
        }

        test("distribution serializes each target amount against the prompt") {
            val msg = responseTo(SimDecision.Distribution(linkedMapOf(300 to 1, 361 to 1)), gsId = 392, respId = 544)
            msg.type shouldBe ClientMessageType.DistributionResp_097b
            msg.gameStateId shouldBe 392
            msg.respId shouldBe 544
            msg.distributionResp.distributionsList.map { it.instanceId to it.amount } shouldBe
                listOf(300 to 1, 361 to 1)
        }

        test("assign damage echoes each attacker's (target, damage) pairs") {
            val decision =
                SimDecision.AssignDamage(
                    listOf(
                        SimDecision.DamageAssignerDecision(
                            instanceId = 263,
                            totalDamage = 5,
                            assignments =
                                listOf(
                                    SimDecision.DamageAssignmentDecision(400, minDamage = 3, maxDamage = 5, assignedDamage = 3),
                                    SimDecision.DamageAssignmentDecision(401, minDamage = 2, maxDamage = 5, assignedDamage = 2),
                                    SimDecision.DamageAssignmentDecision(402, minDamage = 0, maxDamage = 5, assignedDamage = 0),
                                ),
                        ),
                    ),
                )
            val proposal =
                CopilotProposalRealizer.realize(
                    decision,
                    GREMessageType.AssignDamageReq_695e,
                    seat = 1,
                    gsId = 42,
                    respId = 804,
                )
            proposal.combatDamageAssignments shouldBe
                listOf(
                    CombatDamageAssignment(
                        assignerId = 263,
                        recipients =
                            listOf(
                                CombatDamageRecipient(recipientId = 400, amount = 3),
                                CombatDamageRecipient(recipientId = 401, amount = 2),
                                CombatDamageRecipient(recipientId = 402, amount = 0),
                            ),
                    ),
                )
            val msg = proposal.singleResponse()
            msg.type shouldBe ClientMessageType.AssignDamageResp_097b
            val assigner = msg.assignDamageResp.assignersList.single()
            assigner.instanceId shouldBe 263
            assigner.totalDamage shouldBe 5
            assigner.assignmentsList.map {
                listOf(it.instanceId, it.minDamage, it.maxDamage, it.assignedDamage)
            } shouldBe listOf(listOf(400, 3, 5, 3), listOf(401, 2, 5, 2), listOf(402, 0, 5, 0))
        }

        test("scry keep-on-top puts every id in the top group and nothing on the bottom") {
            val msg = responseTo(SimDecision.GroupTop(listOf(1, 2, 3)))
            msg.type shouldBe ClientMessageType.GroupResp_097b
            val groups = msg.groupResp.groupsList
            groups[0].idsList shouldBe listOf(1, 2, 3)
            groups[1].idsList.shouldBeEmpty()
        }
    })

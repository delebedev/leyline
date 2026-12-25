package leyline.copilot

import forge.card.MagicColor
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import leyline.bridge.types.StaticChoiceIds
import leyline.game.data.CardRepository
import leyline.game.mapping.ZoneIds
import leyline.game.snapshot.GsmSnapshot
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.AttackState
import wotc.mtgo.gre.external.messaging.Messages.Blocker
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionReq
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionsReq
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.CounterPair
import wotc.mtgo.gre.external.messaging.Messages.CounterType
import wotc.mtgo.gre.external.messaging.Messages.DeclareBlockersReq
import wotc.mtgo.gre.external.messaging.Messages.DistributionReq
import wotc.mtgo.gre.external.messaging.Messages.EffectCostReq
import wotc.mtgo.gre.external.messaging.Messages.EffectCostType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.KeyValuePairInfo
import wotc.mtgo.gre.external.messaging.Messages.KeyValuePairValueType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ManaInfo
import wotc.mtgo.gre.external.messaging.Messages.ModalOption
import wotc.mtgo.gre.external.messaging.Messages.ModalReq
import wotc.mtgo.gre.external.messaging.Messages.MulliganReq
import wotc.mtgo.gre.external.messaging.Messages.NumericInputReq
import wotc.mtgo.gre.external.messaging.Messages.NumericInputType
import wotc.mtgo.gre.external.messaging.Messages.PayCostsReq
import wotc.mtgo.gre.external.messaging.Messages.Phase
import wotc.mtgo.gre.external.messaging.Messages.PlayerInfo
import wotc.mtgo.gre.external.messaging.Messages.SelectAction
import wotc.mtgo.gre.external.messaging.Messages.SelectCountersReq
import wotc.mtgo.gre.external.messaging.Messages.SelectNReq
import wotc.mtgo.gre.external.messaging.Messages.SelectTargetsReq
import wotc.mtgo.gre.external.messaging.Messages.SelectionListType
import wotc.mtgo.gre.external.messaging.Messages.StaticList
import wotc.mtgo.gre.external.messaging.Messages.Step
import wotc.mtgo.gre.external.messaging.Messages.Target
import wotc.mtgo.gre.external.messaging.Messages.TargetSelection
import wotc.mtgo.gre.external.messaging.Messages.TurnInfo
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import wotc.mtgo.gre.external.messaging.Messages.ZoneInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneType
import io.kotest.matchers.string.shouldContain as shouldContainString

private fun decodeSingle(hex: String): ClientToGREMessage {
    val bytes = ByteArray(hex.length / 2) { index -> hex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    return ClientToGREMessage.parseFrom(bytes)
}

/**
 * End-to-end consult: serialize a running game's GSM, hand it with the game's
 * own pending prompt to [SnapshotConsult], and verify the proposal comes back
 * in the SOURCE game's id space (instanceIds from the source GSM, not the
 * hydrated game's own allocations) with a position eval attached.
 */
@Suppress("MissingAssertSoftly", "LargeClass") // End-to-end prompt families share one snapshot-consult fixture.
class SnapshotConsultTest :
    SessionTest({

        // The catalog fails before the game exists, or after Forge applies the board, while the bridge registers its cards.
        for (board in listOf(
            UnbuildableBoard("projecting it", cardRepositoryFailingOn(), UNREADABLE_GRP_ID, "project"),
            UnbuildableBoard(
                "registering its cards",
                cardRepositoryFailingOnName("Grizzly Bears"),
                TestCardRegistry.ensureCardRegistered("Grizzly Bears"),
                "puzzle_application",
            ),
        )) {
            test("a board the consult cannot rebuild while ${board.where} answers unrealizable and unsafe instead of throwing") {
                val gsm =
                    GameStateMessage
                        .newBuilder()
                        .setGameStateId(40)
                        .setTurnInfo(
                            TurnInfo
                                .newBuilder()
                                .setPhase(Phase.Main1_a549)
                                .setActivePlayer(1)
                                .setTurnNumber(5),
                        ).addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(1).setLifeTotal(20))
                        .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(2).setLifeTotal(20))
                        .addZones(
                            ZoneInfo
                                .newBuilder()
                                .setZoneId(7)
                                .setType(ZoneType.Battlefield)
                                .addObjectInstanceIds(101),
                        ).addGameObjects(
                            GameObjectInfo
                                .newBuilder()
                                .setInstanceId(101)
                                .setGrpId(board.grpId)
                                .setType(GameObjectType.Card)
                                .setZoneId(7)
                                .setOwnerSeatId(1)
                                .setControllerSeatId(1)
                                .addCardTypes(wotc.mtgo.gre.external.messaging.Messages.CardType.Enchantment),
                        ).build()
                val prompt =
                    GREToClientMessage
                        .newBuilder()
                        .setType(GREMessageType.ActionsAvailableReq_695e)
                        .setGameStateId(40)
                        .setMsgId(41)
                        .setActionsAvailableReq(
                            ActionsAvailableReq.newBuilder().addActions(Action.newBuilder().setActionType(ActionType.Pass)),
                        ).build()

                val response = SnapshotConsult.consult(gsm, prompt, 1, board.repo)
                val decision = SnapshotConsult.decide(gsm, prompt, 1, board.repo)

                assertSoftly {
                    response.proposal.intent shouldBe "unrealizable"
                    response.proposal.reason
                        .shouldNotBeNull()
                        .shouldStartWith(
                            "snapshot unavailable: hydration failed at ${board.stage}: IllegalStateException: card catalog unavailable",
                        )
                    response.eval shouldBe null
                    response.fidelity.grade shouldBe "unsafe"
                    response.fidelity.delivery shouldBe "unavailable"
                    response.fidelity.unavailableReasons shouldBe listOf("hydration:${board.stage}:IllegalStateException")
                    (decision.result as PromptDecisionResult.Unavailable).detail shouldBe response.proposal.reason
                    decision.fidelity shouldBe response.fidelity
                }
            }
        }

        test("effect-cost prompt resolves an ability object to its source card") {
            val sourceId = 218
            val abilityId = 283
            val gsm =
                GameStateMessage
                    .newBuilder()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(abilityId)
                            .setType(GameObjectType.Ability)
                            .setParentId(sourceId),
                    ).build()
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.PayCostsReq_695e)
                    .setPrompt(leyline.game.bundle.promptWithCardId(promptId = 14_424, cardId = abilityId))
                    .setPayCostsReq(
                        PayCostsReq
                            .newBuilder()
                            .setEffectCostReq(
                                EffectCostReq
                                    .newBuilder()
                                    .setEffectCostType(EffectCostType.Select_a59c)
                                    .setCostSelection(
                                        SelectNReq
                                            .newBuilder()
                                            .setMinSel(1)
                                            .setMaxSel(1)
                                            .addIds(202),
                                    ),
                            ),
                    ).build()

            normalizePayCostsSource(gsm, prompt)
                .prompt
                .parametersList
                .single()
                .numberValue shouldBe sourceId
        }

        val costCases =
            listOf(
                Triple("Fear of Isolation", ZoneType.Battlefield, RETURN_COST_CONSULT_PUZZLE),
                Triple("Cobbled Lancer", ZoneType.Graveyard, EXILE_COST_CONSULT_PUZZLE),
                Triple("Final Flourish", ZoneType.Battlefield, KICKER_COST_CONSULT_PUZZLE),
            )
        for ((sourceName, candidateZone, puzzle) in costCases) {
            session("consult pays the non-mana cost of $sourceName", puzzle = puzzle) {
                val sourceBridge = bridge
                val snap = GsmSnapshot.capture(sourceBridge.getGame()!!, sourceBridge, "consult", 0)
                val gsm = StateMapper.buildFromSnapshot(snap, 0, "consult", sourceBridge, viewingSeatId = 1).gsm
                val sourceGrpId = TestCardRegistry.repo.findGrpIdByName(sourceName).shouldNotBeNull()
                val source = gsm.gameObjectsList.single { it.grpId == sourceGrpId }
                val zone =
                    gsm.zonesList.single {
                        it.type == candidateZone && (it.ownerSeatId == 1 || candidateZone == ZoneType.Battlefield)
                    }
                val candidates =
                    gsm.gameObjectsList
                        .filter {
                            it.zoneId == zone.zoneId &&
                                it.ownerSeatId == 1 &&
                                (
                                    sourceName != "Final Flourish" ||
                                        wotc.mtgo.gre.external.messaging.Messages.CardType.Creature in it.cardTypesList
                                )
                        }.map { it.instanceId }
                val prompt =
                    GREToClientMessage
                        .newBuilder()
                        .setType(GREMessageType.PayCostsReq_695e)
                        .setGameStateId(gsm.gameStateId)
                        .setMsgId(42)
                        .setPrompt(leyline.game.bundle.promptWithCardId(promptId = 1499, cardId = source.instanceId))
                        .setPayCostsReq(
                            PayCostsReq.newBuilder().setEffectCostReq(
                                EffectCostReq
                                    .newBuilder()
                                    .setEffectCostType(EffectCostType.Select_a59c)
                                    .setCostSelection(
                                        SelectNReq
                                            .newBuilder()
                                            .setMinSel(1)
                                            .setMaxSel(1)
                                            .addAllIds(candidates),
                                    ),
                            ),
                        ).build()
                val result = SnapshotConsult.consult(gsm, prompt, 1, TestCardRegistry.repo)
                result.proposal.intent shouldBe "pay_cost"
                result.proposal.responseIds.shouldHaveSize(1)
                (result.proposal.responseIds.single() in candidates) shouldBe true
            }
        }

        session(
            "consult proposes the lethal bolt in source-game ids with eval",
            puzzle = CONSULT_PROPOSES_LETHAL_BOLT_PUZZLE,
        ) {
            // The harness seeds its initial Full GSM into the accumulator rather
            // than the message log; rebuild the same wire Full GSM here.
            val sourceBridge = bridge
            val snap = GsmSnapshot.capture(sourceBridge.getGame()!!, sourceBridge, "consult", 0)
            val gsm =
                StateMapper
                    .buildFromSnapshot(snap, 0, "consult", sourceBridge, viewingSeatId = 1)
                    .gsm
            val aar = allMessages.last { it.hasActionsAvailableReq() }

            val result =
                SnapshotConsult.consult(
                    gsm = gsm,
                    prompt = aar,
                    seat = 1,
                    cardRepository = TestCardRegistry.repo,
                )

            result.proposal.intent shouldBe "cast"
            val boltGrpId = TestCardRegistry.repo.findGrpIdByName("Lightning Bolt").shouldNotBeNull()
            val card = result.proposal.card.shouldNotBeNull()
            card.grpId shouldBe boltGrpId

            // The load-bearing assertion: the proposal references the SOURCE
            // game's instanceId for the bolt, so the response is submittable
            // against the source game as-is.
            val sourceBoltIids =
                gsm.gameObjectsList.filter { it.grpId == boltGrpId }.map { it.instanceId }
            sourceBoltIids.shouldNotBeEmpty()
            (card.instanceId in sourceBoltIids) shouldBe true

            result.proposal.responses.shouldNotBeEmpty()
            result.eval.shouldNotBeNull()
            result.fidelity.grade shouldBe "high_fidelity"
            result.fidelity.features
                .first { it.feature == "marked_damage" }
                .status shouldBe "carried"
            result.fidelity.features
                .first { it.feature == "attachments" }
                .status shouldBe "carried"
            result.fidelity.features
                .first { it.feature == "mana_pool" }
                .status shouldBe "carried"
        }

        session(
            "consult proposes a cast after the source game's land drop is spent",
            puzzle = CONSULT_PROPOSES_CAST_AFTER_PUZZLE,
        ) {
            // Spend the land drop in the source game; the follow-up prompt
            // offers casts only. Hydration resets the drop, so the consult
            // must re-derive "drop spent" from the prompt — otherwise the AI
            // holds every spell waiting to play a land it can no longer play.
            playLand()
            val aar = allMessages.last { it.hasActionsAvailableReq() }
            aar.actionsAvailableReq.actionsList.none {
                it.actionType == wotc.mtgo.gre.external.messaging.Messages.ActionType.Play_add3
            } shouldBe
                true

            val sourceBridge = bridge
            val snap = GsmSnapshot.capture(sourceBridge.getGame()!!, sourceBridge, "consult", 0)
            val gsm =
                StateMapper
                    .buildFromSnapshot(snap, 0, "consult", sourceBridge, viewingSeatId = 1)
                    .gsm

            val result =
                SnapshotConsult.consult(
                    gsm = gsm,
                    prompt = aar,
                    seat = 1,
                    cardRepository = TestCardRegistry.repo,
                )

            result.proposal.intent shouldBe "cast"
            result.proposal.card
                .shouldNotBeNull()
                .name shouldBe "Raging Goblin"
        }

        test("seat two consult proposes a playable land in source-game ids and seating") {
            val mountainGrpId = TestCardRegistry.repo.findGrpIdByName("Mountain").shouldNotBeNull()
            val sourceIid = 9001
            val gsm =
                GameStateMessage
                    .newBuilder()
                    .setGameStateId(39)
                    .setTurnInfo(
                        TurnInfo
                            .newBuilder()
                            .setPhase(Phase.Main1_a549)
                            .setTurnNumber(1)
                            .setActivePlayer(2)
                            .setPriorityPlayer(2)
                            .setDecisionPlayer(2),
                    ).addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(1).setLifeTotal(20))
                    .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(2).setLifeTotal(20))
                    .addZones(
                        ZoneInfo
                            .newBuilder()
                            .setZoneId(ZoneIds.P2_HAND)
                            .setType(ZoneType.Hand)
                            .setVisibility(Visibility.Private)
                            .setOwnerSeatId(2)
                            .addViewers(2)
                            .addObjectInstanceIds(sourceIid),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(sourceIid)
                            .setGrpId(mountainGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(ZoneIds.P2_HAND)
                            .setVisibility(Visibility.Private)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2),
                    ).build()
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.ActionsAvailableReq_695e)
                    .setMsgId(17)
                    .setGameStateId(39)
                    .addSystemSeatIds(2)
                    .setActionsAvailableReq(
                        ActionsAvailableReq
                            .newBuilder()
                            .addActions(
                                Action
                                    .newBuilder()
                                    .setActionType(ActionType.Play_add3)
                                    .setGrpId(mountainGrpId)
                                    .setInstanceId(sourceIid),
                            ).addActions(Action.newBuilder().setActionType(ActionType.Pass)),
                    ).build()

            val result =
                SnapshotConsult.consult(
                    gsm = gsm,
                    prompt = prompt,
                    seat = 2,
                    cardRepository = TestCardRegistry.repo,
                )

            result.proposal.intent shouldBe "play_land"
            result.proposal.card
                .shouldNotBeNull()
                .instanceId shouldBe sourceIid
            val response = decodeSingle(result.proposal.responses.single())
            response.systemSeatId shouldBe 2
            response.performActionResp.actionsList.single().let { action ->
                action.actionType shouldBe ActionType.Play_add3
                action.instanceId shouldBe sourceIid
            }
        }

        test("forced distribution consult returns injectable target amounts") {
            val gsm =
                GameStateMessage
                    .newBuilder()
                    .setGameStateId(392)
                    .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(1).setLifeTotal(20))
                    .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(2).setLifeTotal(20))
                    .build()
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.DistributionReq_695e)
                    .setGameStateId(392)
                    .setMsgId(544)
                    .addSystemSeatIds(1)
                    .setDistributionReq(
                        DistributionReq
                            .newBuilder()
                            .setMinAmount(2)
                            .setMaxAmount(2)
                            .setMinPerTarget(1)
                            .addAllTargetIds(listOf(300, 361))
                            .addAllValidSelectedTargetIds(listOf(300, 361)),
                    ).build()

            val result = SnapshotConsult.consult(gsm, prompt, 1, TestCardRegistry.repo)

            result.proposal.intent shouldBe "distribute"
            result.proposal.promptKey shouldBe "392:544"
            result.proposal.responseIds shouldBe listOf(300, 361)
            result.fidelity.grade shouldBe "prompt_safe"
            decodeSingle(result.proposal.responses.single())
                .distributionResp.distributionsList
                .map { it.instanceId to it.amount } shouldBe
                listOf(300 to 1, 361 to 1)
        }

        test("a colour choice with nothing on the stack names one allowed colour") {
            // protocol: SelectNReq. A complete enum list carries no ids; the answer is the selected enum value.
            val gsm =
                GameStateMessage
                    .newBuilder()
                    .setGameStateId(142)
                    .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(1).setLifeTotal(20))
                    .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(2).setLifeTotal(20))
                    .build()
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.SelectNreq)
                    .setGameStateId(142)
                    .setMsgId(186)
                    .addSystemSeatIds(1)
                    .setSelectNReq(
                        SelectNReq
                            .newBuilder()
                            .setMinSel(1)
                            .setMaxSel(1)
                            .setListType(SelectionListType.Static)
                            .setStaticList(StaticList.Colors),
                    ).build()

            val result = SnapshotConsult.consult(gsm, prompt, 1, TestCardRegistry.repo)

            assertSoftly(result.proposal) {
                intent shouldBe "select_n"
                promptKey shouldBe "142:186"
                responseIds shouldHaveSize 1
            }
            decodeSingle(result.proposal.responses.single()).selectNResp.idsList shouldBe result.proposal.responseIds
        }

        test("a colour choice named by its card asks that card's colour-choice ability") {
            // protocol: SelectNReq. Story Circle's "as this enters, choose a color" picks the opponent's colour.
            // The card's own spell has no colour logic, so asking it lands on the seat's own white.
            val storyCircle = 400
            val gsm =
                colourGsm(
                    ColourCard(storyCircle, "Story Circle", ZoneIds.P1_HAND, 1),
                    ColourCard(401, "Serra Angel", ZoneIds.BATTLEFIELD, 1),
                    ColourCard(402, "Raging Goblin", ZoneIds.BATTLEFIELD, 2),
                    ColourCard(403, "Raging Goblin", ZoneIds.BATTLEFIELD, 2),
                )
            val result = SnapshotConsult.consult(gsm, colourPrompt(minSel = 1, cardId = storyCircle), 1, TestCardRegistry.repo)

            result.proposal.responseIds shouldBe listOfNotNull(StaticChoiceIds.colorIdForMask(MagicColor.RED))
        }

        test("a two-colour choice with nothing to ask names the seat's two most common colours") {
            // protocol: SelectNReq. minSel 2 needs two distinct colours, not one.
            val gsm =
                colourGsm(
                    ColourCard(401, "Serra Angel", ZoneIds.BATTLEFIELD, 1),
                    ColourCard(404, "Llanowar Elves", ZoneIds.BATTLEFIELD, 1),
                    ColourCard(402, "Raging Goblin", ZoneIds.BATTLEFIELD, 2),
                )
            val result = SnapshotConsult.consult(gsm, colourPrompt(minSel = 2), 1, TestCardRegistry.repo)

            result.proposal.responseIds.toSet() shouldBe
                setOfNotNull(StaticChoiceIds.colorIdForMask(MagicColor.WHITE), StaticChoiceIds.colorIdForMask(MagicColor.GREEN))
        }

        test("an odd-or-even choice named by its card answers with Forge AI's parity") {
            // protocol: SelectNReq.parities. Lavabrink Venturer weighs the opponent's power by mana-value parity.
            // Serra Angel (mana value 5) leaves odd, StaticList_Parities value 1; a fixed answer would be even.
            val venturer = 400
            val gsm =
                colourGsm(
                    ColourCard(venturer, "Lavabrink Venturer", ZoneIds.P1_HAND, 1),
                    ColourCard(402, "Serra Angel", ZoneIds.BATTLEFIELD, 2),
                )
            val result = SnapshotConsult.consult(gsm, staticPrompt(StaticList.Parities, cardId = venturer), 1, TestCardRegistry.repo)

            assertSoftly(result.proposal) {
                intent shouldBe "select_n"
                responseIds shouldBe listOf(1)
                reason shouldBe null
            }
            decodeSingle(result.proposal.responses.single()).selectNResp.idsList shouldBe result.proposal.responseIds
        }

        test("a single-pick choice over a static list no mapping answers takes a marked fixed value") {
            // protocol: SelectNReq.parities. With no source card there is nothing to ask; even (0) is a legal parity.
            val result = SnapshotConsult.consult(colourGsm(), staticPrompt(StaticList.Parities), 1, TestCardRegistry.repo)

            assertSoftly(result.proposal) {
                intent shouldBe "select_n"
                responseIds shouldBe listOf(0)
                reason shouldBe "unconsidered: a fixed value of Parities; no choice was weighed"
            }
        }

        test("an odd-or-even choice named by a card without a parity choice takes the marked fixed value") {
            // protocol: SelectNReq.parities. Serra Angel has no odd-or-even step, so there is nothing to ask.
            val angel = 400
            val gsm = colourGsm(ColourCard(angel, "Serra Angel", ZoneIds.P1_HAND, 1))
            val result = SnapshotConsult.consult(gsm, staticPrompt(StaticList.Parities, cardId = angel), 1, TestCardRegistry.repo)

            result.proposal.responseIds shouldBe listOf(0)
            result.proposal.reason shouldBe "unconsidered: a fixed value of Parities; no choice was weighed"
        }

        test("a static list whose accepted values depend on the effect gets no fixed value") {
            // protocol: SelectNReq. A creature-type choice may refuse any one fixed subtype.
            val result = SnapshotConsult.consult(colourGsm(), staticPrompt(StaticList.CreatureTypes), 1, TestCardRegistry.repo)

            result.proposal.intent shouldBe "unrealizable"
        }

        test("a counter selection paying a card's remove-counter cost answers with Forge AI's counter") {
            // protocol: SelectCountersReq. Slumbering Walker removes "a counter" from itself; Forge AI removes a
            // -1/-1 counter first, while the fewest counters in the request's order would take its +1/+1 counter.
            val result = SnapshotConsult.consult(walkerGsm(), counterPrompt(cardId = WALKER_ID), 1, TestCardRegistry.repo)

            assertSoftly(result.proposal) {
                intent shouldBe "select_counters"
                responseIds shouldBe listOf(WALKER_ID)
                reason shouldBe null
            }
            val response = decodeSingle(result.proposal.responses.single())
            response.type shouldBe ClientMessageType.SelectCountersResp_097b
            response.selectCountersResp.selectionsList shouldBe listOf(counterPair(CounterType.M1M1, 1))
        }

        test("a counter selection with no remove-counter cost to ask takes the fewest counters, marked") {
            // protocol: SelectCountersReq. Without a source card there is nothing to ask.
            val prompt = counterPrompt(cardId = null, allowCancel = AllowCancel.No_a526)
            val result = SnapshotConsult.consult(walkerGsm(), prompt, 1, TestCardRegistry.repo)

            assertSoftly(result.proposal) {
                intent shouldBe "select_counters"
                reason shouldBe "unconsidered: the fewest counters the request accepts; no choice was weighed"
            }
            decodeSingle(result.proposal.responses.single()).selectCountersResp.selectionsList shouldBe
                listOf(counterPair(CounterType.P1P1, 1))
        }

        test("a counter removal Forge AI would decline is not proposed") {
            // protocol: SelectCountersReq. Magmasaur "may remove a +1/+1 counter"; with one left, removing it kills the
            // creature, so Forge AI declines. With three, it removes one.
            fun magmasaur(counters: Int) =
                colourGsm(ColourCard(WALKER_ID, "Magmasaur", ZoneIds.BATTLEFIELD, 1))
                    .toBuilder()
                    .addPersistentAnnotations(counterAnnotation(301, CounterType.P1P1, counters))
                    .build()

            fun prompt(counters: Int) =
                counterPrompt(cardId = WALKER_ID)
                    .toBuilder()
                    .apply { selectCountersReqBuilder.clearCounterPairs().addCounterPairs(counterPair(CounterType.P1P1, counters)) }
                    .build()

            val declined = SnapshotConsult.consult(magmasaur(1), prompt(1), 1, TestCardRegistry.repo).proposal
            val removed = SnapshotConsult.consult(magmasaur(3), prompt(3), 1, TestCardRegistry.repo).proposal
            assertSoftly {
                declined.intent shouldBe "unrealizable"
                declined.reason.shouldNotBeNull() shouldContainString "Forge AI declines the removal"
                removed.intent shouldBe "select_counters"
                removed.reason shouldBe null
            }
        }

        test("a counter selection the seat may decline gets no unweighed removal") {
            // protocol: SelectCountersReq. Without a source card Forge AI cannot weigh removing against declining.
            SnapshotConsult.consult(walkerGsm(), counterPrompt(cardId = null), 1, TestCardRegistry.repo).proposal.intent shouldBe
                "unrealizable"
        }

        test("a counter selection that accepts none takes none, marked") {
            // protocol: SelectCountersReq. An empty selection is the fewest counters a request with minSel 0 accepts.
            val prompt =
                counterPrompt(cardId = null, allowCancel = AllowCancel.No_a526)
                    .toBuilder()
                    .apply { selectCountersReqBuilder.setMinSel(0) }
                    .build()
            val result = SnapshotConsult.consult(walkerGsm(), prompt, 1, TestCardRegistry.repo)

            assertSoftly(result.proposal) {
                intent shouldBe "select_counters"
                reason shouldBe "unconsidered: the fewest counters the request accepts; no choice was weighed"
            }
            decodeSingle(result.proposal.responses.single()).selectCountersResp.selectionsCount shouldBe 0
        }

        test("a counter selection with too few counters offered gets no answer") {
            // protocol: SelectCountersReq. Two counters cannot be taken from a single +1/+1 counter.
            val prompt =
                counterPrompt(cardId = null)
                    .toBuilder()
                    .apply {
                        selectCountersReqBuilder
                            .setMinSel(2)
                            .setMaxSel(2)
                            .clearCounterPairs()
                            .addCounterPairs(counterPair(CounterType.P1P1, 1))
                    }.build()

            SnapshotConsult.consult(walkerGsm(), prompt, 1, TestCardRegistry.repo).proposal.intent shouldBe "unrealizable"
        }

        test("a colour choice named by its card still answers with that card's colour") {
            // protocol: SelectNReq. The fixed value never replaces a mapped colour choice.
            val storyCircle = 400
            val gsm =
                colourGsm(
                    ColourCard(storyCircle, "Story Circle", ZoneIds.P1_HAND, 1),
                    ColourCard(401, "Serra Angel", ZoneIds.BATTLEFIELD, 1),
                    ColourCard(402, "Raging Goblin", ZoneIds.BATTLEFIELD, 2),
                )
            val result = SnapshotConsult.consult(gsm, colourPrompt(minSel = 1, cardId = storyCircle), 1, TestCardRegistry.repo)

            result.proposal.responseIds shouldBe listOfNotNull(StaticChoiceIds.colorIdForMask(MagicColor.RED))
            result.proposal.reason shouldBe null
        }

        for (seat in 1..2) {
            test("seat $seat target consult asks Forge AI about its trigger waiting on the stack") {
                // protocol: object_type/Ability. The prompt's source is the ability object, whose parent is the
                // permanent the trigger belongs to. Listing order puts the weaker creature first, so a pick that
                // ignores the ability lands on it; the trigger's own Forge AI destroys the stronger one.
                val prompt =
                    GREToClientMessage
                        .newBuilder()
                        .setType(GREMessageType.SelectTargetsReq_695e)
                        .setMsgId(91)
                        .setGameStateId(88)
                        .addSystemSeatIds(seat)
                        .setSelectTargetsReq(
                            SelectTargetsReq
                                .newBuilder()
                                .setSourceId(PENDING_TRIGGER_ID)
                                .addTargets(
                                    TargetSelection
                                        .newBuilder()
                                        .setTargetIdx(1)
                                        .setMinTargets(1)
                                        .setMaxTargets(1)
                                        .apply {
                                            listOf(WEAKER_CREATURE_ID, STRONGER_CREATURE_ID).forEach {
                                                addTargets(
                                                    Target.newBuilder().setTargetInstanceId(it).setLegalAction(SelectAction.Select_a1ad),
                                                )
                                            }
                                        },
                                ),
                        ).build()

                val result = SnapshotConsult.consult(pendingTriggerGsm(seat), prompt, seat, TestCardRegistry.repo)

                result.proposal.intent shouldBe "target"
                result.proposal.responseIds shouldBe listOf(STRONGER_CREATURE_ID)
                result.fidelity.features
                    .single { it.feature == "stack" }
                    .status shouldBe "carried"
            }
        }

        test("a stack ability keeps the targets its TargetSpec names") {
            // protocol: annotation/TargetSpec. The opponent's trigger is imported for the other seat's consult too.
            val targetSpec = targetSpec(listOf(WEAKER_CREATURE_ID))
            val gsm = pendingTriggerGsm(seat = 1).toBuilder().addPersistentAnnotations(targetSpec).build()
            val hydrated = SnapshotHydration.hydrateWithReport(gsm, consultSeat = 2, cardRepository = TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val entry = SnapshotStackImport.importedAbility(game, PENDING_TRIGGER_ID).shouldNotBeNull()
                entry.activatingPlayer shouldBe hydrated.bridge.getPlayer(leyline.bridge.types.SeatId(1))
                // Forge fires this trigger as mandatory: its effect has no cost and no optional decider.
                entry.isMandatory shouldBe true
                hydrated.fidelity.features
                    .single { it.feature == "stack" }
                    .status shouldBe "carried"
                entry.targets
                    .map { hydrated.bridge.instanceId(it as forge.game.card.Card) } shouldBe listOf(WEAKER_CREATURE_ID)
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("an imported optional trigger keeps its optional flag and decider") {
            // Gravedigger's return trigger is a "you may" trigger: Forge fires it optional, decided by its controller.
            val gsm = pendingTriggerGsm(seat = 1, source = "Gravedigger")
            val hydrated = SnapshotHydration.hydrateWithReport(gsm, consultSeat = 1, cardRepository = TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val entry = SnapshotStackImport.importedAbility(game, PENDING_TRIGGER_ID).shouldNotBeNull()
                val controller = hydrated.bridge.getPlayer(leyline.bridge.types.SeatId(1))
                entry.isMandatory shouldBe false
                (entry as forge.game.trigger.WrappedAbility).decider shouldBe controller
                entry.activatingPlayer shouldBe controller
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("a stack ability whose TargetSpec names a target the snapshot lacks counts as approximated") {
            // protocol: annotation/TargetSpec. A target outside the projected state cannot be restored.
            val unprojected = 999
            val targetSpec = targetSpec(listOf(WEAKER_CREATURE_ID, unprojected))
            val gsm = pendingTriggerGsm(seat = 1).toBuilder().addPersistentAnnotations(targetSpec).build()
            val hydrated = SnapshotHydration.hydrateWithReport(gsm, consultSeat = 1, cardRepository = TestCardRegistry.repo)
            try {
                val stack = hydrated.fidelity.features.single { it.feature == "stack" }
                stack.status shouldBe "approximated"
                stack.instanceIds shouldBe listOf(PENDING_TRIGGER_ID)
                stack.detail shouldBe "some stack entries lack targets"
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("a stack ability targeting another stack object counts as approximated") {
            // protocol: annotation/TargetSpec. The seat's spell on the stack rides the hand line, so its
            // projected card is not the stack object the ability targets.
            val spellId = 800
            val gsm = withStackSpell(pendingTriggerGsm(seat = 2), spellId, "Murder", seat = 1)
            val hydrated =
                SnapshotHydration.hydrateWithReport(
                    gsm.toBuilder().addPersistentAnnotations(targetSpec(listOf(spellId))).build(),
                    consultSeat = 1,
                    cardRepository = TestCardRegistry.repo,
                )
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                SnapshotStackImport
                    .importedAbility(game, PENDING_TRIGGER_ID)
                    .shouldNotBeNull()
                    .targets
                    .shouldBeEmpty()
                hydrated.fidelity.features
                    .single { it.feature == "stack" }
                    .instanceIds shouldBe listOf(PENDING_TRIGGER_ID)
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        for (name in listOf("Bonecrusher Giant", "Stomp", "Harnfel, Horn of Bounty", "Waildrifter", "Deluge of the Dead")) {
            test("an opponent's $name is on the rebuilt stack below the trigger that targets it") {
                val spellId = 800
                val gsm =
                    withStackSpell(pendingTriggerGsm(seat = 1), spellId, name, seat = 2)
                        .toBuilder()
                        .addPersistentAnnotations(targetSpec(listOf(spellId)))
                        .build()
                val hydrated = SnapshotHydration.hydrateWithReport(gsm, consultSeat = 1, cardRepository = TestCardRegistry.repo)
                try {
                    val entries =
                        hydrated.bridge
                            .getGame()
                            .shouldNotBeNull()
                            .stack
                            .map { it.spellAbility }
                    entries.size shouldBe 2
                    entries.last().isSpell shouldBe true
                    entries.last().hostCard.name shouldBe name
                    entries.first().targets.toList() shouldBe listOf(entries.last())
                    hydrated.fidelity.features
                        .single { it.feature == "stack" }
                        .status shouldBe "carried"
                } finally {
                    hydrated.bridge.teardownResources()
                }
            }
        }

        for ((name, choice, status) in listOf(
            Triple("Murder", null, "carried"),
            Triple("Murder", AnnotationType.CastingTimeOption, "approximated"),
            Triple("Farewell", null, "approximated"),
            Triple("Blaze", null, "approximated"),
        )) {
            test("an opponent's $name ${if (choice == null) "without" else "with"} a casting option keeps its target and is $status") {
                val spellId = 800
                val base = withStackSpell(pendingTriggerGsm(seat = 1), spellId, name, seat = 2).toBuilder()
                if (name != "Farewell") base.addPersistentAnnotations(targetSpec(listOf(STRONGER_CREATURE_ID), affector = spellId))
                if (choice != null) {
                    base.addPersistentAnnotations(
                        AnnotationInfo
                            .newBuilder()
                            .setId(10)
                            .addType(choice)
                            .addAffectedIds(spellId),
                    )
                }
                val hydrated = SnapshotHydration.hydrateWithReport(base.build(), consultSeat = 1, cardRepository = TestCardRegistry.repo)
                try {
                    val game = hydrated.bridge.getGame().shouldNotBeNull()
                    val spell = SnapshotStackImport.importedAbility(game, spellId).shouldNotBeNull()
                    spell.targets.map { hydrated.bridge.instanceId(it as forge.game.card.Card) } shouldBe
                        if (name == "Farewell") emptyList() else listOf(STRONGER_CREATURE_ID)
                    hydrated.fidelity.features.single { it.feature == "stack" }.let {
                        it.status shouldBe status
                        it.instanceIds shouldBe if (status == "carried") emptyList() else listOf(spellId)
                    }
                } finally {
                    hydrated.bridge.teardownResources()
                }
            }
        }

        test("a counterspell names the spell Forge AI picks, not the first one listed") {
            val counterId = 803
            val spells = mapOf(801 to "Grizzly Bears", 802 to "Serra Angel")
            var gsm = withStackSpell(pendingTriggerGsm(seat = 2), counterId, "Hurl into History", seat = 1)
            for ((id, name) in spells) gsm = withStackSpell(gsm, id, name, seat = 2)

            val result = SnapshotConsult.consult(gsm, targetPrompt(counterId, spells.keys.toList()), 1, TestCardRegistry.repo)

            result.proposal.responseIds shouldBe listOf(802)
        }

        test("an imported entry is found by reference, not by a stack ID Forge reuses") {
            val hydrated =
                SnapshotHydration.hydrateWithReport(
                    pendingTriggerGsm(seat = 1),
                    consultSeat = 1,
                    cardRepository = TestCardRegistry.repo,
                )
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val imported = SnapshotStackImport.importedAbility(game, PENDING_TRIGGER_ID).shouldNotBeNull()
                val bears = game.cardsInGame.first { it.name == "Grizzly Bears" }
                val later = bears.spellAbilities.first().copy(bears, bears.controller, false, true)
                SnapshotStackImport
                    .stackDeque(game.stack)
                    .addFirst(forge.game.spellability.SpellAbilityStackInstance(later, PENDING_TRIGGER_ID))

                SnapshotStackImport.importedAbility(game, PENDING_TRIGGER_ID) shouldBe imported
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("an imported ability's colour consult asks its choose-a-colour step") {
            // protocol: SelectNReq. Chromatic Armor's activated ability puts a counter, then its ChooseColor
            // step picks the opponent's colour. The root step has no colour logic and picks the seat's white.
            val armor = 450
            val armorAbility = 750
            val board =
                colourGsm(
                    ColourCard(armor, "Chromatic Armor", ZoneIds.BATTLEFIELD, 1),
                    ColourCard(451, "Serra Angel", ZoneIds.BATTLEFIELD, 1),
                    ColourCard(452, "Raging Goblin", ZoneIds.BATTLEFIELD, 2),
                    ColourCard(453, "Raging Goblin", ZoneIds.BATTLEFIELD, 2),
                )
            val abilityGrpId = activatedAbilityGrpId(board, armor)
            val gsm =
                board
                    .toBuilder()
                    .addZones(
                        ZoneInfo
                            .newBuilder()
                            .setZoneId(ZoneIds.STACK)
                            .setType(ZoneType.Stack)
                            .setVisibility(Visibility.Public)
                            .addObjectInstanceIds(armorAbility),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(armorAbility)
                            .setGrpId(abilityGrpId)
                            .setType(GameObjectType.Ability)
                            .setZoneId(ZoneIds.STACK)
                            .setVisibility(Visibility.Public)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .setParentId(armor),
                    ).build()

            val result = SnapshotConsult.consult(gsm, colourPrompt(minSel = 1, cardId = armorAbility), 1, TestCardRegistry.repo)

            result.fidelity.features
                .single { it.feature == "stack" }
                .status shouldBe "carried"
            result.proposal.responseIds shouldBe listOfNotNull(StaticChoiceIds.colorIdForMask(MagicColor.RED))
        }

        val sorceryRebuilds =
            listOf(
                "an optional cost" to ("Kavu Titan" to ::kickerPrompt),
                "a casting-time X" to ("Blaze" to ::castingTimeXPrompt),
                "an X asked on its own" to ("Blaze" to ::numericXPrompt),
                "a sacrifice cost" to ("Bone Splinters" to ::sacrificeCostPrompt),
            )
        for ((label, case) in sorceryRebuilds) {
            val (card, prompt) = case
            test("$label for $card is asked of Forge AI while an imported trigger is on the stack") {
                // A sorcery-speed spell fails Forge's timing check once the hydrated stack holds an import,
                // so the rebuild that the decision reads skips the check.
                val handId = 810
                val gsm = withHandCard(pendingTriggerGsm(seat = 1), handId, card)

                val consult = SnapshotConsult.decide(gsm, prompt(handId), 1, TestCardRegistry.repo)

                (consult.result as PromptDecisionResult.Chosen).source shouldBe PromptDecisionSource.ForgeAi
            }
        }

        for (spell in listOf("Murder", "Feed the Swarm")) {
            test("a $spell target consult under an opponent's stack trigger asks about $spell") {
                // protocol: object_type/Ability. The opponent's imported trigger tops the stack; the prompt's
                // source is the seat's own spell, which rides the hand line and is rebuilt without a timing
                // check. Asking about the trigger instead finds no legal pick and falls back to list order.
                val spellId = 800
                val base = pendingTriggerGsm(seat = 1)
                val stackIndex = base.zonesList.indexOfFirst { it.type == ZoneType.Stack }
                val gsm =
                    base
                        .toBuilder()
                        .setZones(stackIndex, base.getZones(stackIndex).toBuilder().addObjectInstanceIds(spellId))
                        .addGameObjects(
                            GameObjectInfo
                                .newBuilder()
                                .setInstanceId(spellId)
                                .setGrpId(TestCardRegistry.ensureCardRegistered(spell))
                                .setType(GameObjectType.Card)
                                .setZoneId(ZoneIds.STACK)
                                .setVisibility(Visibility.Public)
                                .setOwnerSeatId(2)
                                .setControllerSeatId(2),
                        ).build()
                val prompt =
                    GREToClientMessage
                        .newBuilder()
                        .setType(GREMessageType.SelectTargetsReq_695e)
                        .setMsgId(92)
                        .setGameStateId(88)
                        .addSystemSeatIds(2)
                        .setSelectTargetsReq(
                            SelectTargetsReq
                                .newBuilder()
                                .setSourceId(spellId)
                                .addTargets(
                                    TargetSelection
                                        .newBuilder()
                                        .setTargetIdx(1)
                                        .setMinTargets(1)
                                        .setMaxTargets(1)
                                        .apply {
                                            listOf(WEAKER_CREATURE_ID, STRONGER_CREATURE_ID).forEach {
                                                addTargets(
                                                    Target.newBuilder().setTargetInstanceId(it).setLegalAction(SelectAction.Select_a1ad),
                                                )
                                            }
                                        },
                                ),
                        ).build()
                // Seat 1's creatures are the opponent's here; the seat-1 fixture places them on seat 2.
                val mirrored =
                    gsm
                        .toBuilder()
                        .clearGameObjects()
                        .addAllGameObjects(
                            gsm.gameObjectsList.map {
                                if (it.instanceId == WEAKER_CREATURE_ID || it.instanceId == STRONGER_CREATURE_ID) {
                                    it
                                        .toBuilder()
                                        .setOwnerSeatId(1)
                                        .setControllerSeatId(1)
                                        .build()
                                } else {
                                    it
                                }
                            },
                        ).build()

                val result = SnapshotConsult.consult(mirrored, prompt, 2, TestCardRegistry.repo)

                result.proposal.responseIds shouldBe listOf(STRONGER_CREATURE_ID)
            }
        }

        test("a hosted game's live stack top leads the card rebuild; a hydrated game's stack top never answers") {
            pendingAbility(hydrated = false, imported = { "imported" }, stackTop = { "stack top" }, rebuilt = { "rebuilt" }) shouldBe
                "stack top"
            pendingAbility(hydrated = false, imported = { "imported" }, stackTop = { null }, rebuilt = { "rebuilt" }) shouldBe "rebuilt"
            pendingAbility(hydrated = true, imported = { "imported" }, stackTop = { "stack top" }, rebuilt = { "rebuilt" }) shouldBe
                "imported"
            pendingAbility(hydrated = true, imported = { null }, stackTop = { "stack top" }, rebuilt = { "rebuilt" }) shouldBe "rebuilt"
            pendingAbility<String>(hydrated = true, imported = { null }, stackTop = { "stack top" }, rebuilt = { null }) shouldBe null
        }

        test("fully committed blocker snapshot submits without reinterpreting the accepted declaration") {
            val attackerGrpId = TestCardRegistry.repo.findGrpIdByName("Raging Goblin").shouldNotBeNull()
            val attackerIds = (1001..1006).toList()
            val blockerIds = (2001..2003).toList()
            val gsm =
                GameStateMessage
                    .newBuilder()
                    .setGameStateId(345)
                    .setTurnInfo(
                        TurnInfo
                            .newBuilder()
                            .setPhase(Phase.Combat_a549)
                            .setStep(Step.DeclareBlock_a2cb)
                            .setTurnNumber(13)
                            .setActivePlayer(1)
                            .setPriorityPlayer(1)
                            .setDecisionPlayer(2),
                    ).addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(1).setLifeTotal(21))
                    .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(2).setLifeTotal(5))
                    .addZones(
                        ZoneInfo
                            .newBuilder()
                            .setZoneId(ZoneIds.BATTLEFIELD)
                            .setType(ZoneType.Battlefield)
                            .setVisibility(Visibility.Public)
                            .addAllObjectInstanceIds(attackerIds + blockerIds),
                    ).apply {
                        attackerIds.forEach { instanceId ->
                            addGameObjects(
                                GameObjectInfo
                                    .newBuilder()
                                    .setInstanceId(instanceId)
                                    .setGrpId(attackerGrpId)
                                    .setType(GameObjectType.Card)
                                    .setZoneId(ZoneIds.BATTLEFIELD)
                                    .setVisibility(Visibility.Public)
                                    .setOwnerSeatId(1)
                                    .setControllerSeatId(1)
                                    .setAttackState(AttackState.Attacking),
                            )
                        }
                        blockerIds.forEach { instanceId ->
                            addGameObjects(
                                GameObjectInfo
                                    .newBuilder()
                                    .setInstanceId(instanceId)
                                    .setGrpId(attackerGrpId)
                                    .setType(GameObjectType.Card)
                                    .setZoneId(ZoneIds.BATTLEFIELD)
                                    .setVisibility(Visibility.Public)
                                    .setOwnerSeatId(2)
                                    .setControllerSeatId(2),
                            )
                        }
                    }.build()
            val committed = blockerIds.zip(attackerIds.take(blockerIds.size))
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.DeclareBlockersReq_695e)
                    .setMsgId(526)
                    .setGameStateId(345)
                    .addSystemSeatIds(2)
                    .setDeclareBlockersReq(
                        DeclareBlockersReq.newBuilder().apply {
                            committed.forEach { (blocker, attacker) ->
                                addBlockers(
                                    Blocker
                                        .newBuilder()
                                        .setBlockerInstanceId(blocker)
                                        .addSelectedAttackerInstanceIds(attacker)
                                        .setMaxAttackers(1),
                                )
                            }
                        },
                    ).build()

            val result =
                SnapshotConsult.consult(
                    gsm = gsm,
                    prompt = prompt,
                    seat = 2,
                    cardRepository = TestCardRegistry.repo,
                )

            result.proposal.intent shouldBe "submit_blockers"
            result.proposal.responseIds shouldBe emptyList()
            decodeSingle(result.proposal.responses.single()).type shouldBe ClientMessageType.SubmitBlockersReq
        }

        session(
            "consult targets the OPPONENT player for a player-burn spell",
            puzzle = CONSULT_TARGETS_OPPONENT_PLAYER_PUZZLE,
        ) {
            // Cast in the source game up to the targeting prompt, then consult
            // the snapshot about that prompt. The hydrated game has no bound
            // targeting ability, so this exercises the required-target path
            // where both candidates are players — the pick must be the
            // opponent's face (seat 2), never our own.
            castSpellByName("Lava Axe").shouldBeTrue()
            val targetsReq = allMessages.last { it.hasSelectTargetsReq() }

            val sourceBridge = bridge
            val snap = GsmSnapshot.capture(sourceBridge.getGame()!!, sourceBridge, "consult", 0)
            val gsm =
                StateMapper
                    .buildFromSnapshot(snap, 0, "consult", sourceBridge, viewingSeatId = 1)
                    .gsm

            val result =
                SnapshotConsult.consult(
                    gsm = gsm,
                    prompt = targetsReq,
                    seat = 1,
                    cardRepository = TestCardRegistry.repo,
                )

            result.proposal.intent shouldBe "target"
            result.proposal.responseIds shouldBe listOf(2)
        }

        session(
            "target consult reproduces the live decision byte-for-byte (rebuilt ability)",
            puzzle = TARGET_CONSULT_REPRODUCES_LIVE_PUZZLE,
        ) {
            // Multiple legal targets (two enemy creatures + both faces): the
            // pre-rebuild fallback picked by list order, not by the AI's
            // judgement. The contract under test: the hydrated consult routes
            // through the same ability the live game consults, so the response
            // bytes are identical — whatever the AI's pick is.
            castSpellByName("Shock").shouldBeTrue()
            val targetsReq = allMessages.last { it.hasSelectTargetsReq() }

            val sourceBridge = bridge
            val live = CopilotProposalService(sourceBridge, leyline.bridge.types.SeatId(1)).propose(targetsReq)
            live.responses.shouldNotBeEmpty()

            val snap = GsmSnapshot.capture(sourceBridge.getGame()!!, sourceBridge, "consult", 0)
            val gsm =
                StateMapper
                    .buildFromSnapshot(snap, 0, "consult", sourceBridge, viewingSeatId = 1)
                    .gsm
            val result =
                SnapshotConsult.consult(
                    gsm = gsm,
                    prompt = targetsReq,
                    seat = 1,
                    cardRepository = TestCardRegistry.repo,
                )

            result.proposal.responses shouldBe live.responses
        }

        session(
            "bounded target consult realizes zero-to-two and one-to-two groups",
            puzzle = BOUNDED_TARGET_CONSULT_REALIZES_PUZZLE,
        ) {
            val sourceBridge = bridge
            val gsm =
                StateMapper
                    .buildFromSnapshot(
                        GsmSnapshot.capture(sourceBridge.getGame()!!, sourceBridge, "consult", 0),
                        0,
                        "consult",
                        sourceBridge,
                        viewingSeatId = 1,
                    ).gsm
            val candidateIds = listOf(human.battlefield.iid("Grizzly Bears"), ai.battlefield.iid("Raging Goblin"))

            fun prompt(
                min: Int,
                max: Int,
                msgId: Int,
            ): GREToClientMessage =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.SelectTargetsReq_695e)
                    .setMsgId(msgId)
                    .setGameStateId(gsm.gameStateId)
                    .addSystemSeatIds(1)
                    .setSelectTargetsReq(
                        SelectTargetsReq
                            .newBuilder()
                            .addTargets(
                                TargetSelection
                                    .newBuilder()
                                    .setTargetIdx(1)
                                    .setMinTargets(min)
                                    .setMaxTargets(max)
                                    .apply {
                                        candidateIds.forEach { instanceId ->
                                            addTargets(
                                                Target
                                                    .newBuilder()
                                                    .setTargetInstanceId(instanceId)
                                                    .setLegalAction(SelectAction.Select_a1ad),
                                            )
                                        }
                                    },
                            ),
                    ).build()

            fun consult(prompt: GREToClientMessage): ClientToGREMessage =
                decodeSingle(
                    SnapshotConsult
                        .consult(gsm = gsm, prompt = prompt, seat = 1, cardRepository = TestCardRegistry.repo)
                        .proposal.responses
                        .single(),
                )

            consult(prompt(min = 0, max = 2, msgId = 61)).type shouldBe ClientMessageType.SubmitTargetsReq
            val required = consult(prompt(min = 1, max = 2, msgId = 62))
            required.type shouldBe ClientMessageType.SelectTargetsResp_097b
            required.selectTargetsResp.target.targetsList shouldHaveSize 1
            required.selectTargetsResp.target.targetIdx shouldBe 1
        }

        session(
            "multi-group target consult advances one group per echoed prompt",
            puzzle = MULTI_GROUP_TARGET_CONSULT_PUZZLE,
        ) {
            val ownIds = listOf(human.battlefield.iid("Grizzly Bears"), human.battlefield.iid("Walking Corpse"))
            val opponentIds = listOf(ai.battlefield.iid("Raging Goblin"), ai.battlefield.iid("Centaur Courser"))
            val sourceBridge = bridge
            val gsm =
                StateMapper
                    .buildFromSnapshot(
                        GsmSnapshot.capture(sourceBridge.getGame()!!, sourceBridge, "consult", 0),
                        0,
                        "consult",
                        sourceBridge,
                        viewingSeatId = 1,
                    ).gsm

            fun target(
                instanceId: Int,
                selected: Boolean,
            ): Target =
                Target
                    .newBuilder()
                    .setTargetInstanceId(instanceId)
                    .setLegalAction(if (selected) SelectAction.Unselect else SelectAction.Select_a1ad)
                    .build()

            fun group(
                targetIdx: Int,
                candidates: List<Int>,
                selectedIds: List<Int>,
            ): TargetSelection =
                TargetSelection
                    .newBuilder()
                    .setTargetIdx(targetIdx)
                    .setMinTargets(1)
                    .setMaxTargets(1)
                    .apply {
                        if (selectedIds.isEmpty()) {
                            candidates.forEach { addTargets(target(it, selected = false)) }
                        } else {
                            selectedIds.forEach { addTargets(target(it, selected = true)) }
                            setSelectedTargets(selectedIds.size)
                        }
                    }.build()

            fun prompt(
                msgId: Int,
                selectedOwn: List<Int> = emptyList(),
                selectedOpponent: List<Int> = emptyList(),
            ): GREToClientMessage =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.SelectTargetsReq_695e)
                    .setMsgId(msgId)
                    .setGameStateId(gsm.gameStateId)
                    .addSystemSeatIds(1)
                    .setSelectTargetsReq(
                        SelectTargetsReq
                            .newBuilder()
                            .addTargets(group(1, ownIds, selectedOwn))
                            .addTargets(group(2, opponentIds, selectedOpponent)),
                    ).build()

            fun consult(prompt: GREToClientMessage): ClientToGREMessage =
                decodeSingle(
                    SnapshotConsult
                        .consult(gsm = gsm, prompt = prompt, seat = 1, cardRepository = TestCardRegistry.repo)
                        .proposal.responses
                        .single(),
                )

            val first = consult(prompt(msgId = 71))
            first.type shouldBe ClientMessageType.SelectTargetsResp_097b
            first.selectTargetsResp.target.targetIdx shouldBe 1
            val selectedOwn =
                first.selectTargetsResp.target.targetsList
                    .single()
                    .targetInstanceId
            ownIds shouldContain selectedOwn

            val second = consult(prompt(msgId = 72, selectedOwn = listOf(selectedOwn)))
            second.type shouldBe ClientMessageType.SelectTargetsResp_097b
            second.selectTargetsResp.target.targetIdx shouldBe 2
            val selectedOpponent =
                second.selectTargetsResp.target.targetsList
                    .single()
                    .targetInstanceId
            opponentIds shouldContain selectedOpponent

            consult(
                prompt(msgId = 73, selectedOwn = listOf(selectedOwn), selectedOpponent = listOf(selectedOpponent)),
            ).type shouldBe
                ClientMessageType.SubmitTargetsReq

            val repair = consult(prompt(msgId = 74, selectedOpponent = opponentIds))
            repair.type shouldBe ClientMessageType.SelectTargetsResp_097b
            repair.selectTargetsResp.target.targetIdx shouldBe 2
            repair.selectTargetsResp.target.targetsList
                .single()
                .legalAction shouldBe SelectAction.Unselect
        }

        session(
            "modal consult retains the prompt ctoId in proposal and response",
            puzzle = MODAL_CONSULT_RETAINS_PROMPT_PUZZLE,
        ) {
            val sourceBridge = bridge
            val snap = GsmSnapshot.capture(sourceBridge.getGame()!!, sourceBridge, "consult", 0)
            val gsm =
                StateMapper
                    .buildFromSnapshot(snap, 0, "consult", sourceBridge, viewingSeatId = 1)
                    .gsm
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.CastingTimeOptionsReq_695e)
                    .setMsgId(91)
                    .setGameStateId(gsm.gameStateId)
                    .addSystemSeatIds(1)
                    .setCastingTimeOptionsReq(
                        CastingTimeOptionsReq
                            .newBuilder()
                            .addCastingTimeOptionReq(
                                CastingTimeOptionReq
                                    .newBuilder()
                                    .setCtoId(3)
                                    .setCastingTimeOptionType(CastingTimeOptionType.Modal_a7b4)
                                    .setIsRequired(true)
                                    .setModalReq(
                                        ModalReq
                                            .newBuilder()
                                            .setMinSel(1)
                                            .setMaxSel(1)
                                            .addModalOptions(ModalOption.newBuilder().setGrpId(42_001)),
                                    ),
                            ),
                    ).build()

            val result =
                SnapshotConsult.consult(
                    gsm = gsm,
                    prompt = prompt,
                    seat = 1,
                    cardRepository = TestCardRegistry.repo,
                )

            result.proposal.intent shouldBe "modal"
            result.proposal.ctoId shouldBe 3
            result.proposal.modalGrpIds shouldBe listOf(42_001)
            val response = decodeSingle(result.proposal.responses.single())
            response.castingTimeOptionsResp.castingTimeOptionResp.ctoId shouldBe 3
            response.castingTimeOptionsResp.castingTimeOptionResp.chooseModalResp.grpIdsList shouldBe listOf(42_001)
        }

        test("relevant unresolved state returns no deliverable response") {
            TestCardRegistry.repo.register(990_003, "Restricted Office // Lecture Hall")
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.ActionsAvailableReq_695e)
                    .setMsgId(17)
                    .setGameStateId(39)
                    .setActionsAvailableReq(
                        ActionsAvailableReq
                            .newBuilder()
                            .addActions(Action.newBuilder().setActionType(ActionType.Pass)),
                    ).build()

            val result = SnapshotConsult.consult(copiedRoomGsm(), prompt, 1, TestCardRegistry.repo)

            result.fidelity.delivery shouldBe "unavailable"
            result.proposal.intent shouldBe "unrealizable"
            result.proposal.responses shouldBe emptyList()
        }

        test("missing floating mana safely passes priority") {
            val gsm =
                copiedRoomGsm()
                    .toBuilder()
                    .clearGameObjects()
                    .setPlayers(
                        0,
                        copiedRoomGsm().getPlayers(0).toBuilder().addManaPool(
                            ManaInfo
                                .newBuilder()
                                .setManaId(1)
                                .setColor(ManaColor.AnyColor)
                                .setCount(1),
                        ),
                    ).build()
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.ActionsAvailableReq_695e)
                    .setMsgId(17)
                    .setGameStateId(39)
                    .setActionsAvailableReq(
                        ActionsAvailableReq.newBuilder().addActions(Action.newBuilder().setActionType(ActionType.Pass)),
                    ).build()

            val result = SnapshotConsult.consult(gsm, prompt, 1, TestCardRegistry.repo)

            result.fidelity.unavailableReasons shouldBe listOf("mana_pool:missing")
            result.proposal.intent shouldBe "pass"
            val response = decodeSingle(result.proposal.responses.single())
            response.gameStateId shouldBe 39
            response.respId shouldBe 17
            response.performActionResp.actionsList
                .single()
                .actionType shouldBe ActionType.Pass
        }

        test("unrelated unresolved state permits a prompt-complete mulligan response") {
            TestCardRegistry.repo.register(990_003, "Restricted Office // Lecture Hall")
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.MulliganReq_aa0d)
                    .setMsgId(18)
                    .setGameStateId(39)
                    .setMulliganReq(MulliganReq.getDefaultInstance())
                    .build()

            val result = SnapshotConsult.consult(copiedRoomGsm(), prompt, 1, TestCardRegistry.repo)

            result.fidelity.delivery shouldBe "valid"
            result.proposal.intent shouldBe "keep_hand"
            result.proposal.responses.shouldNotBeEmpty()
        }
    })

private data class ColourCard(
    val instanceId: Int,
    val name: String,
    val zone: Int,
    val seat: Int,
)

/** Main phase on seat 1's turn with [cards] in place. */
private fun colourGsm(vararg cards: ColourCard): GameStateMessage {
    val objects =
        cards.map { card ->
            GameObjectInfo
                .newBuilder()
                .setInstanceId(card.instanceId)
                .setGrpId(TestCardRegistry.ensureCardRegistered(card.name))
                .setType(GameObjectType.Card)
                .setZoneId(card.zone)
                .setVisibility(if (card.zone == ZoneIds.BATTLEFIELD) Visibility.Public else Visibility.Private)
                .setOwnerSeatId(card.seat)
                .setControllerSeatId(card.seat)
                .build()
        }
    return GameStateMessage
        .newBuilder()
        .setGameStateId(142)
        .setTurnInfo(
            TurnInfo
                .newBuilder()
                .setPhase(Phase.Main1_a549)
                .setTurnNumber(5)
                .setActivePlayer(1)
                .setPriorityPlayer(1)
                .setDecisionPlayer(1),
        ).addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(1).setLifeTotal(20))
        .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(2).setLifeTotal(20))
        .addZones(
            ZoneInfo
                .newBuilder()
                .setZoneId(ZoneIds.BATTLEFIELD)
                .setType(ZoneType.Battlefield)
                .setVisibility(Visibility.Public)
                .addAllObjectInstanceIds(objects.filter { it.zoneId == ZoneIds.BATTLEFIELD }.map { it.instanceId }),
        ).addZones(
            ZoneInfo
                .newBuilder()
                .setZoneId(ZoneIds.P1_HAND)
                .setType(ZoneType.Hand)
                .setVisibility(Visibility.Private)
                .setOwnerSeatId(1)
                .addViewers(1)
                .addAllObjectInstanceIds(objects.filter { it.zoneId == ZoneIds.P1_HAND }.map { it.instanceId }),
        ).addAllGameObjects(objects)
        .build()
}

/** A static colour SelectNReq for seat 1, naming [cardId] as its source when given. */
private fun colourPrompt(
    minSel: Int,
    cardId: Int? = null,
): GREToClientMessage =
    GREToClientMessage
        .newBuilder()
        .setType(GREMessageType.SelectNreq)
        .setGameStateId(142)
        .setMsgId(187)
        .addSystemSeatIds(1)
        .apply { cardId?.let { setPrompt(leyline.game.bundle.promptWithCardId(promptId = 1, cardId = it)) } }
        .setSelectNReq(
            SelectNReq
                .newBuilder()
                .setMinSel(minSel)
                .setMaxSel(minSel)
                .setListType(SelectionListType.Static)
                .setStaticList(StaticList.Colors),
        ).build()

private const val WALKER_ID = 348

private fun counterPair(
    type: CounterType,
    count: Int,
): CounterPair =
    CounterPair
        .newBuilder()
        .setInstanceId(WALKER_ID)
        .setCounterType(type)
        .setCount(count)
        .build()

private fun counterAnnotation(
    id: Int,
    type: CounterType,
    count: Int,
): AnnotationInfo =
    AnnotationInfo
        .newBuilder()
        .setId(id)
        .addType(AnnotationType.Counter_803b)
        .addAffectedIds(WALKER_ID)
        .addDetails(
            KeyValuePairInfo
                .newBuilder()
                .setKey("count")
                .setType(KeyValuePairValueType.Int32)
                .addValueInt32(count),
        ).addDetails(
            KeyValuePairInfo
                .newBuilder()
                .setKey("counter_type")
                .setType(KeyValuePairValueType.Int32)
                .addValueInt32(type.number),
        ).build()

/** Seat 1's Slumbering Walker on the battlefield with a +1/+1 counter and two -1/-1 counters. */
private fun walkerGsm(): GameStateMessage =
    colourGsm(ColourCard(WALKER_ID, "Slumbering Walker", ZoneIds.BATTLEFIELD, 1))
        .toBuilder()
        .addPersistentAnnotations(counterAnnotation(301, CounterType.P1P1, 1))
        .addPersistentAnnotations(counterAnnotation(302, CounterType.M1M1, 2))
        .build()

/** "Remove a counter from this creature" for seat 1, naming [cardId] as its source when given. */
private fun counterPrompt(
    cardId: Int?,
    allowCancel: AllowCancel = AllowCancel.Continue,
): GREToClientMessage =
    GREToClientMessage
        .newBuilder()
        .setType(GREMessageType.SelectCountersReq_695e)
        .setGameStateId(142)
        .setMsgId(188)
        .addSystemSeatIds(1)
        .setAllowCancel(allowCancel)
        .apply { cardId?.let { setPrompt(leyline.game.bundle.promptWithCardId(promptId = 15539, cardId = it)) } }
        .setSelectCountersReq(
            SelectCountersReq
                .newBuilder()
                .setMinSel(1)
                .setMaxSel(1)
                .setSourceId(354)
                .addCounterPairs(counterPair(CounterType.P1P1, 1))
                .addCounterPairs(counterPair(CounterType.M1M1, 2)),
        ).build()

/** A complete single-pick SelectNReq over [list] for seat 1, naming [cardId] as its source when given. */
private fun staticPrompt(
    list: StaticList,
    cardId: Int? = null,
): GREToClientMessage =
    colourPrompt(minSel = 1, cardId = cardId)
        .toBuilder()
        .apply { selectNReqBuilder.setStaticList(list) }
        .build()

private const val PENDING_TRIGGER_SOURCE_ID = 500
private const val PENDING_TRIGGER_ID = 700
private const val WEAKER_CREATURE_ID = 601
private const val STRONGER_CREATURE_ID = 602

/**
 * Main phase: [seat]'s [source] trigger (by default a destroy trigger) waits on the stack, the
 * opponent controls a weaker and a stronger creature.
 */
private fun pendingTriggerGsm(
    seat: Int,
    source: String = "Ravenous Chupacabra",
): GameStateMessage {
    val opponent = 3 - seat
    val sourceGrpId = TestCardRegistry.ensureCardRegistered(source)
    val triggerGrpId =
        TestCardRegistry.repo
            .findByGrpId(sourceGrpId)
            .shouldNotBeNull()
            .abilityIds
            .single()
            .first

    fun card(
        instanceId: Int,
        name: String,
        controller: Int,
    ) = GameObjectInfo
        .newBuilder()
        .setInstanceId(instanceId)
        .setGrpId(TestCardRegistry.ensureCardRegistered(name))
        .setType(GameObjectType.Card)
        .setZoneId(ZoneIds.BATTLEFIELD)
        .setVisibility(Visibility.Public)
        .setOwnerSeatId(controller)
        .setControllerSeatId(controller)
    return GameStateMessage
        .newBuilder()
        .setGameStateId(88)
        .setTurnInfo(
            TurnInfo
                .newBuilder()
                .setPhase(Phase.Main1_a549)
                .setTurnNumber(5)
                .setActivePlayer(seat)
                .setPriorityPlayer(seat)
                .setDecisionPlayer(seat),
        ).addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(1).setLifeTotal(20))
        .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(2).setLifeTotal(20))
        .addZones(
            ZoneInfo
                .newBuilder()
                .setZoneId(ZoneIds.BATTLEFIELD)
                .setType(ZoneType.Battlefield)
                .setVisibility(Visibility.Public)
                .addAllObjectInstanceIds(listOf(PENDING_TRIGGER_SOURCE_ID, WEAKER_CREATURE_ID, STRONGER_CREATURE_ID)),
        ).addZones(
            ZoneInfo
                .newBuilder()
                .setZoneId(ZoneIds.STACK)
                .setType(ZoneType.Stack)
                .setVisibility(Visibility.Public)
                .addObjectInstanceIds(PENDING_TRIGGER_ID),
        ).addGameObjects(card(PENDING_TRIGGER_SOURCE_ID, source, seat))
        .addGameObjects(card(WEAKER_CREATURE_ID, "Grizzly Bears", opponent))
        .addGameObjects(card(STRONGER_CREATURE_ID, "Serra Angel", opponent))
        .addGameObjects(
            GameObjectInfo
                .newBuilder()
                .setInstanceId(PENDING_TRIGGER_ID)
                .setGrpId(triggerGrpId)
                .setType(GameObjectType.Ability)
                .setZoneId(ZoneIds.STACK)
                .setVisibility(Visibility.Public)
                .setOwnerSeatId(seat)
                .setControllerSeatId(seat)
                .setParentId(PENDING_TRIGGER_SOURCE_ID)
                .setObjectSourceGrpId(sourceGrpId),
        ).build()
}

/** Asks seat 1 for one target of [sourceId] among [targets]. */
private fun targetPrompt(
    sourceId: Int,
    targets: List<Int>,
): GREToClientMessage =
    GREToClientMessage
        .newBuilder()
        .setType(GREMessageType.SelectTargetsReq_695e)
        .setMsgId(92)
        .setGameStateId(88)
        .addSystemSeatIds(1)
        .setSelectTargetsReq(
            SelectTargetsReq
                .newBuilder()
                .setSourceId(sourceId)
                .addTargets(
                    TargetSelection
                        .newBuilder()
                        .setTargetIdx(1)
                        .setMinTargets(1)
                        .setMaxTargets(1)
                        .addAllTargets(
                            targets.map {
                                Target
                                    .newBuilder()
                                    .setTargetInstanceId(it)
                                    .setLegalAction(SelectAction.Select_a1ad)
                                    .build()
                            },
                        ),
                ),
        ).build()

/** One `TargetSpec` row: the first target group of [affector], by default the pending trigger, naming [targets]. */
private fun targetSpec(
    targets: List<Int>,
    affector: Int = PENDING_TRIGGER_ID,
): AnnotationInfo =
    AnnotationInfo
        .newBuilder()
        .setId(9)
        .addType(AnnotationType.TargetSpec)
        .setAffectorId(affector)
        .addAllAffectedIds(targets)
        .addDetails(
            KeyValuePairInfo
                .newBuilder()
                .setKey("index")
                .setType(KeyValuePairValueType.Int32)
                .addValueInt32(1),
        ).build()

/** [gsm] with seat 1 holding [name] in hand as [instanceId]. */
private fun withHandCard(
    gsm: GameStateMessage,
    instanceId: Int,
    name: String,
): GameStateMessage =
    gsm
        .toBuilder()
        .addZones(
            ZoneInfo
                .newBuilder()
                .setZoneId(ZoneIds.P1_HAND)
                .setType(ZoneType.Hand)
                .setVisibility(Visibility.Private)
                .setOwnerSeatId(1)
                .addViewers(1)
                .addObjectInstanceIds(instanceId),
        ).addGameObjects(
            GameObjectInfo
                .newBuilder()
                .setInstanceId(instanceId)
                .setGrpId(TestCardRegistry.ensureCardRegistered(name))
                .setType(GameObjectType.Card)
                .setZoneId(ZoneIds.P1_HAND)
                .setVisibility(Visibility.Private)
                .setOwnerSeatId(1)
                .setControllerSeatId(1),
        ).build()

/** [gsm] with [seat]'s spell [name] as [instanceId] below the stack's existing objects. */
private fun withStackSpell(
    gsm: GameStateMessage,
    instanceId: Int,
    name: String,
    seat: Int,
): GameStateMessage {
    val stackIndex = gsm.zonesList.indexOfFirst { it.type == ZoneType.Stack }
    return gsm
        .toBuilder()
        .setZones(stackIndex, gsm.getZones(stackIndex).toBuilder().addObjectInstanceIds(instanceId))
        .addGameObjects(
            GameObjectInfo
                .newBuilder()
                .setInstanceId(instanceId)
                .setGrpId(TestCardRegistry.ensureCardRegistered(name))
                .setType(GameObjectType.Card)
                .setZoneId(ZoneIds.STACK)
                .setVisibility(Visibility.Public)
                .setOwnerSeatId(seat)
                .setControllerSeatId(seat),
        ).build()
}

/** The catalog row of [cardId]'s activated ability, as a hydration of [gsm] resolves it. */
private fun activatedAbilityGrpId(
    gsm: GameStateMessage,
    cardId: Int,
): Int {
    val hydrated = SnapshotHydration.hydrateWithReport(gsm, consultSeat = 1, cardRepository = TestCardRegistry.repo)
    try {
        val bridge = hydrated.bridge
        val forgeId = bridge.getForgeCardId(leyline.bridge.types.InstanceId(cardId)).shouldNotBeNull()
        val card = bridge.findCard(forgeId).shouldNotBeNull()
        val ability = card.spellAbilities.first { it.isActivatedAbility }
        return bridge.resolveAbilityIdentity(card, ability).shouldNotBeNull().abilityGrpId
    } finally {
        hydrated.bridge.teardownResources()
    }
}

/** Seat 1's kicker choice for [cardId]: the optional cost, or done. */
private fun kickerPrompt(cardId: Int): GREToClientMessage =
    castingTimeOptions(
        CastingTimeOptionReq
            .newBuilder()
            .setCtoId(2)
            .setAffectedId(cardId)
            .setCastingTimeOptionType(CastingTimeOptionType.Kicker),
        CastingTimeOptionReq
            .newBuilder()
            .setCtoId(1)
            .setIsRequired(true)
            .setCastingTimeOptionType(CastingTimeOptionType.Done),
    )

/** Seat 1's X choice for [cardId]. */
private fun castingTimeXPrompt(cardId: Int): GREToClientMessage =
    castingTimeOptions(
        CastingTimeOptionReq
            .newBuilder()
            .setCtoId(3)
            .setAffectedId(cardId)
            .setIsRequired(true)
            .setCastingTimeOptionType(CastingTimeOptionType.ChooseX_a7b4)
            .setNumericInputReq(NumericInputReq.newBuilder().setMinValue(0).setMaxValue(10)),
    )

/** Seat 1's X for [cardId], asked in its own request while the card is still in hand. */
private fun numericXPrompt(cardId: Int): GREToClientMessage =
    GREToClientMessage
        .newBuilder()
        .setType(GREMessageType.NumericInputReq_695e)
        .setGameStateId(88)
        .setMsgId(95)
        .addSystemSeatIds(1)
        .setNumericInputReq(
            NumericInputReq
                .newBuilder()
                .setMinValue(0)
                .setMaxValue(10)
                .setSourceId(cardId)
                .setNumericInputType(NumericInputType.ChooseX_ad80),
        ).build()

private fun castingTimeOptions(vararg options: CastingTimeOptionReq.Builder): GREToClientMessage =
    GREToClientMessage
        .newBuilder()
        .setType(GREMessageType.CastingTimeOptionsReq_695e)
        .setGameStateId(88)
        .setMsgId(93)
        .addSystemSeatIds(1)
        .setCastingTimeOptionsReq(CastingTimeOptionsReq.newBuilder().addAllCastingTimeOptionReq(options.map { it.build() }))
        .build()

/** Seat 1 sacrificing its pending trigger's source to pay for [cardId]. */
private fun sacrificeCostPrompt(cardId: Int): GREToClientMessage =
    GREToClientMessage
        .newBuilder()
        .setType(GREMessageType.PayCostsReq_695e)
        .setGameStateId(88)
        .setMsgId(94)
        .addSystemSeatIds(1)
        .setPrompt(leyline.game.bundle.promptWithCardId(promptId = 1499, cardId = cardId))
        .setPayCostsReq(
            PayCostsReq.newBuilder().setEffectCostReq(
                EffectCostReq
                    .newBuilder()
                    .setEffectCostType(EffectCostType.Select_a59c)
                    .setCostSelection(
                        SelectNReq
                            .newBuilder()
                            .setMinSel(1)
                            .setMaxSel(1)
                            .addIds(PENDING_TRIGGER_SOURCE_ID),
                    ),
            ),
        ).build()

private fun copiedRoomGsm(): GameStateMessage =
    GameStateMessage
        .newBuilder()
        .setGameStateId(39)
        .setTurnInfo(TurnInfo.newBuilder().setActivePlayer(1).setTurnNumber(3))
        .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(1).setLifeTotal(20))
        .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(2).setLifeTotal(20))
        .addZones(ZoneInfo.newBuilder().setZoneId(ZoneIds.BATTLEFIELD).setType(ZoneType.Battlefield))
        .addGameObjects(
            GameObjectInfo
                .newBuilder()
                .setInstanceId(201)
                .setGrpId(990_003)
                .setType(GameObjectType.Token)
                .setZoneId(ZoneIds.BATTLEFIELD)
                .setOwnerSeatId(2)
                .setControllerSeatId(2)
                .setIsCopy(true)
                .addCardTypes(wotc.mtgo.gre.external.messaging.Messages.CardType.Enchantment)
                .addSubtypes(wotc.mtgo.gre.external.messaging.Messages.SubType.Room),
        ).build()

private val CONSULT_PROPOSES_LETHAL_BOLT_PUZZLE =
    """
    [metadata]
    Name:Snapshot Consult
    Goal:Win
    Turns:5
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=3

    humanhand=Lightning Bolt
    humanbattlefield=Mountain
    humanlibrary=Mountain;Mountain;Mountain
    ailibrary=Mountain;Mountain;Mountain
    """.trimIndent()

private val CONSULT_PROPOSES_CAST_AFTER_PUZZLE =
    """
    [metadata]
    Name:Snapshot Consult Land Drop
    Goal:Win
    Turns:5
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Raging Goblin;Mountain
    humanbattlefield=Mountain
    humanlibrary=Mountain;Mountain;Mountain
    ailibrary=Mountain;Mountain;Mountain
    """.trimIndent()

private val CONSULT_TARGETS_OPPONENT_PLAYER_PUZZLE =
    """
    [metadata]
    Name:Snapshot Consult Player Target
    Goal:Win
    Turns:5
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Lava Axe
    humanbattlefield=Mountain;Mountain;Mountain;Mountain;Mountain
    humanlibrary=Mountain
    ailibrary=Mountain
    """.trimIndent()

private val TARGET_CONSULT_REPRODUCES_LIVE_PUZZLE =
    """
    [metadata]
    Name:Snapshot Consult Target Fidelity
    Goal:Win
    Turns:5
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Shock
    humanbattlefield=Mountain;Mountain
    humanlibrary=Mountain
    aibattlefield=Raging Goblin;Centaur Courser
    ailibrary=Mountain
    """.trimIndent()

private val BOUNDED_TARGET_CONSULT_REALIZES_PUZZLE =
    """
    [metadata]
    Name:Snapshot Consult Bounded Targets
    Goal:Win
    Turns:5
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanbattlefield=Grizzly Bears
    humanlibrary=Forest
    aibattlefield=Raging Goblin
    ailibrary=Mountain
    """.trimIndent()

private val MULTI_GROUP_TARGET_CONSULT_PUZZLE =
    """
    [metadata]
    Name:Snapshot Consult Grouped Targets
    Goal:Win
    Turns:5
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanbattlefield=Grizzly Bears;Walking Corpse
    humanlibrary=Forest
    aibattlefield=Raging Goblin;Centaur Courser
    ailibrary=Mountain
    """.trimIndent()

private val MODAL_CONSULT_RETAINS_PROMPT_PUZZLE =
    """
    [metadata]
    Name:Snapshot Consult Modal Identity
    Goal:Win
    Turns:5
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanbattlefield=Mountain
    humanlibrary=Mountain
    ailibrary=Mountain
    """.trimIndent()

private val RETURN_COST_CONSULT_PUZZLE =
    """
    [metadata]
    Name:Return Cost Consult
    Goal:Win
    Turns:5
    Difficulty:Easy
    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=Fear of Isolation
    humanbattlefield=Island;Island
    humanlibrary=Island
    ailibrary=Mountain
    """.trimIndent()

private val EXILE_COST_CONSULT_PUZZLE =
    """
    [metadata]
    Name:Graveyard Exile Cost Consult
    Goal:Win
    Turns:5
    Difficulty:Easy
    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=Cobbled Lancer
    humanbattlefield=Island
    humangraveyard=Grizzly Bears;Walking Corpse
    humanlibrary=Island
    ailibrary=Mountain
    """.trimIndent()

private val KICKER_COST_CONSULT_PUZZLE =
    """
    [metadata]
    Name:Kicker Sacrifice Cost Consult
    Goal:Win
    Turns:5
    Difficulty:Easy
    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=Final Flourish
    humanbattlefield=Swamp;Swamp;Swamp;Grizzly Bears;Walking Corpse
    humanlibrary=Swamp
    aibattlefield=Centaur Courser
    ailibrary=Mountain
    """.trimIndent()

/** A board whose catalog fails while hydration is [where], and the hydration [stage] that reports it. */
private data class UnbuildableBoard(
    val where: String,
    val repo: CardRepository,
    val grpId: Int,
    val stage: String,
)

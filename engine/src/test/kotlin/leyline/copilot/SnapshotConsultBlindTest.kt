package leyline.copilot

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.AssignDamageReq
import wotc.mtgo.gre.external.messaging.Messages.Attacker
import wotc.mtgo.gre.external.messaging.Messages.Blocker
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.CounterPair
import wotc.mtgo.gre.external.messaging.Messages.CounterType
import wotc.mtgo.gre.external.messaging.Messages.DamageAssigner
import wotc.mtgo.gre.external.messaging.Messages.DamageAssignment
import wotc.mtgo.gre.external.messaging.Messages.DamageRecType
import wotc.mtgo.gre.external.messaging.Messages.DamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.DeclareAttackersReq
import wotc.mtgo.gre.external.messaging.Messages.DeclareBlockersReq
import wotc.mtgo.gre.external.messaging.Messages.DistributionReq
import wotc.mtgo.gre.external.messaging.Messages.EffectCostReq
import wotc.mtgo.gre.external.messaging.Messages.EffectCostType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GroupReq
import wotc.mtgo.gre.external.messaging.Messages.GroupSpecification
import wotc.mtgo.gre.external.messaging.Messages.GroupingContext
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ManaRequirement
import wotc.mtgo.gre.external.messaging.Messages.MulliganReq
import wotc.mtgo.gre.external.messaging.Messages.OrderReq
import wotc.mtgo.gre.external.messaging.Messages.PayCostsReq
import wotc.mtgo.gre.external.messaging.Messages.Phase
import wotc.mtgo.gre.external.messaging.Messages.PlayerInfo
import wotc.mtgo.gre.external.messaging.Messages.SearchReq
import wotc.mtgo.gre.external.messaging.Messages.SelectCountersReq
import wotc.mtgo.gre.external.messaging.Messages.SelectNReq
import wotc.mtgo.gre.external.messaging.Messages.SelectTargetsReq
import wotc.mtgo.gre.external.messaging.Messages.SubType
import wotc.mtgo.gre.external.messaging.Messages.SubZoneType
import wotc.mtgo.gre.external.messaging.Messages.TargetSelection
import wotc.mtgo.gre.external.messaging.Messages.TurnInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/**
 * A consult whose board cannot be used keeps its `unrealizable` proposal and unsafe report, and
 * adds a separate answer built from the request alone for the families that allow one.
 */
class SnapshotConsultBlindTest :
    SessionTest({
        val gsId = 40
        val respId = 41
        val requiredAttacker = 501

        fun board(vararg objects: GameObjectInfo.Builder): GameStateMessage.Builder =
            GameStateMessage
                .newBuilder()
                .setGameStateId(gsId)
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
                        .addAllObjectInstanceIds(objects.map { it.instanceId }),
                ).apply { objects.forEach { addGameObjects(it) } }

        fun permanent(
            iid: Int,
            grpId: Int,
            seat: Int,
            type: CardType,
        ): GameObjectInfo.Builder =
            GameObjectInfo
                .newBuilder()
                .setInstanceId(iid)
                .setGrpId(grpId)
                .setType(GameObjectType.Card)
                .setZoneId(7)
                .setOwnerSeatId(seat)
                .setControllerSeatId(seat)
                .addCardTypes(type)

        // The catalog throws naming this permanent, so hydration fails.
        val repo = cardRepositoryFailingOn()

        fun unbuildableBoard(): GameStateMessage = board(permanent(101, UNREADABLE_GRP_ID, 1, CardType.Enchantment)).build()

        // An aura attached to a permanent the card catalog cannot name: verification grades the attachment a mismatch.
        fun unverifiableBoard(): GameStateMessage =
            board(
                permanent(101, TestCardRegistry.ensureCardRegistered("Pacifism"), 1, CardType.Enchantment).addSubtypes(SubType.Aura),
                permanent(201, 990_777, 2, CardType.Creature),
            ).addPersistentAnnotations(
                AnnotationInfo
                    .newBuilder()
                    .setId(300)
                    .addType(AnnotationType.Attachment)
                    .setAffectorId(101)
                    .addAffectedIds(201),
            ).build()

        fun prompt(type: GREMessageType): GREToClientMessage.Builder =
            GREToClientMessage
                .newBuilder()
                .setType(type)
                .setGameStateId(gsId)
                .setMsgId(respId)

        val playerRecipient =
            DamageRecipient
                .newBuilder()
                .setType(DamageRecType.Player_a0e5)
                .setPlayerSystemSeatId(2)

        val seat3Recipient = playerRecipient.clone().setPlayerSystemSeatId(3)

        val creatureRecipient =
            DamageRecipient
                .newBuilder()
                .setType(DamageRecType.PlanesWalker)
                .setPlaneswalkerInstanceId(601)

        fun attackRow(
            iid: Int,
            mustAttack: Boolean = false,
            declared: Boolean = false,
            recipient: DamageRecipient.Builder = playerRecipient,
        ): Attacker.Builder =
            Attacker
                .newBuilder()
                .setAttackerInstanceId(iid)
                .setMustAttack(mustAttack)
                .addLegalDamageRecipients(recipient)
                .apply { if (declared) setSelectedDamageRecipient(recipient) }

        // Shaped like a host request: every request carries one empty mana cost entry.
        fun attackPrompt(
            vararg rows: Attacker.Builder,
            requirements: Boolean = rows.any { it.mustAttack },
            canSubmit: Boolean = true,
        ): GREToClientMessage =
            prompt(GREMessageType.DeclareAttackersReq_695e)
                .setDeclareAttackersReq(
                    DeclareAttackersReq
                        .newBuilder()
                        .setHasRequirements(requirements)
                        .setCanSubmitAttackers(canSubmit)
                        .addManaCost(ManaRequirement.getDefaultInstance())
                        .apply { rows.forEach { addAttackers(it) } },
                ).build()

        // Shaped like a request for an attacker that must be blocked if able.
        fun blockRow(
            iid: Int,
            mustBlock: Boolean = false,
            blocking: Int? = null,
        ): Blocker.Builder =
            Blocker
                .newBuilder()
                .setBlockerInstanceId(iid)
                .setMaxAttackers(1)
                .setMustBlock(mustBlock)
                .apply { if (blocking != null) addSelectedAttackerInstanceIds(blocking) else addAttackerInstanceIds(requiredAttacker) }

        fun blockPrompt(
            vararg rows: Blocker.Builder,
            requirements: Boolean = true,
        ): GREToClientMessage =
            prompt(GREMessageType.DeclareBlockersReq_695e)
                .setDeclareBlockersReq(
                    DeclareBlockersReq
                        .newBuilder()
                        .setHasRequirements(requirements)
                        .addManaCost(ManaRequirement.getDefaultInstance())
                        .apply { rows.forEach { addBlockers(it) } },
                ).build()

        fun counterPrompt(allowCancel: AllowCancel): GREToClientMessage =
            prompt(GREMessageType.SelectCountersReq_695e)
                .setAllowCancel(allowCancel)
                .setSelectCountersReq(
                    SelectCountersReq
                        .newBuilder()
                        .setMinSel(1)
                        .setMaxSel(1)
                        .addCounterPairs(
                            CounterPair
                                .newBuilder()
                                .setInstanceId(101)
                                .setCounterType(CounterType.M1M1)
                                .setCount(1),
                        ),
                ).build()

        data class Family(
            val name: String,
            val prompt: GREToClientMessage,
            val intent: String,
            val responseType: ClientMessageType,
            val responseIds: List<Int>? = emptyList(),
            // A prompt verification does not tie to the board is answered normally whenever the board hydrates.
            val onlyWhenHydrationFails: Boolean = false,
        )

        val families =
            listOf(
                Family(
                    "priority passes",
                    prompt(GREMessageType.ActionsAvailableReq_695e)
                        .setActionsAvailableReq(
                            ActionsAvailableReq.newBuilder().addActions(Action.newBuilder().setActionType(ActionType.Pass)),
                        ).build(),
                    "pass",
                    ClientMessageType.PerformActionResp_097b,
                ),
                Family(
                    "attackers declare a required attacker",
                    attackPrompt(attackRow(requiredAttacker, mustAttack = true), attackRow(502), canSubmit = false),
                    "attack",
                    ClientMessageType.DeclareAttackersResp_097b,
                    listOf(requiredAttacker),
                ),
                Family(
                    "attackers submit once the required attacker is declared",
                    attackPrompt(attackRow(requiredAttacker, mustAttack = true, declared = true), attackRow(502)),
                    "submit_attackers",
                    ClientMessageType.SubmitAttackersReq,
                ),
                Family(
                    "attackers submit nothing when none is required",
                    attackPrompt(attackRow(502)),
                    "submit_attackers",
                    ClientMessageType.SubmitAttackersReq,
                ),
                Family(
                    "blockers declare no blocks",
                    prompt(GREMessageType.DeclareBlockersReq_695e).setDeclareBlockersReq(DeclareBlockersReq.newBuilder()).build(),
                    "block",
                    ClientMessageType.SubmitBlockersReq,
                ),
                Family(
                    "blockers declare a block the request requires",
                    blockPrompt(blockRow(701, mustBlock = true), blockRow(702)),
                    "block",
                    ClientMessageType.DeclareBlockersResp_097b,
                    listOf(701),
                ),
                Family(
                    "blockers submit once the required block is declared",
                    blockPrompt(blockRow(701, mustBlock = true, blocking = requiredAttacker), blockRow(702)),
                    "submit_blockers",
                    ClientMessageType.SubmitBlockersReq,
                ),
                Family(
                    "a mulligan keeps",
                    prompt(GREMessageType.MulliganReq_aa0d).setMulliganReq(MulliganReq.newBuilder()).build(),
                    "keep_hand",
                    ClientMessageType.MulliganResp_097b,
                    onlyWhenHydrationFails = true,
                ),
                // Verification ties a prompt that names the aura to its attachment mismatch.
                Family(
                    "an order keeps the request's order",
                    prompt(GREMessageType.OrderReq_695e).setOrderReq(OrderReq.newBuilder().addIds(201).addIds(101)).build(),
                    "order",
                    ClientMessageType.OrderResp_097b,
                    listOf(201, 101),
                ),
                Family(
                    "a damage assignment echoes the prefilled assignment",
                    prompt(GREMessageType.AssignDamageReq_695e)
                        .setAssignDamageReq(
                            AssignDamageReq.newBuilder().addDamageAssigners(
                                DamageAssigner
                                    .newBuilder()
                                    .setInstanceId(201)
                                    .setTotalDamage(2)
                                    .addAssignments(
                                        DamageAssignment
                                            .newBuilder()
                                            .setInstanceId(101)
                                            .setMinDamage(2)
                                            .setAssignedDamage(2),
                                    ),
                            ),
                        ).build(),
                    "assign_damage",
                    ClientMessageType.AssignDamageResp_097b,
                    listOf(201),
                ),
                Family(
                    "a scry keeps every card on top",
                    prompt(GREMessageType.GroupReq_695e)
                        .setGroupReq(
                            GroupReq
                                .newBuilder()
                                .addInstanceIds(101)
                                .setContext(GroupingContext.Scry_a0f6)
                                .addGroupSpecs(
                                    GroupSpecification
                                        .newBuilder()
                                        .setSubZoneType(SubZoneType.Top)
                                        .setLowerBound(0)
                                        .setUpperBound(1),
                                ).addGroupSpecs(
                                    GroupSpecification
                                        .newBuilder()
                                        .setSubZoneType(SubZoneType.Bottom)
                                        .setLowerBound(0)
                                        .setUpperBound(1),
                                ),
                        ).build(),
                    "group",
                    ClientMessageType.GroupResp_097b,
                    listOf(101),
                ),
                Family(
                    "a distribution with one legal split",
                    prompt(GREMessageType.DistributionReq_695e)
                        .setDistributionReq(
                            DistributionReq
                                .newBuilder()
                                .setMinAmount(3)
                                .setMaxAmount(3)
                                .addTargetIds(101),
                        ).build(),
                    "distribute",
                    ClientMessageType.DistributionResp_097b,
                    null,
                ),
                Family(
                    "an effect cost with every candidate required",
                    prompt(GREMessageType.PayCostsReq_695e)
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
                                            .addIds(201),
                                    ),
                            ),
                        ).build(),
                    "pay_cost",
                    ClientMessageType.EffectCostResp_097b,
                    null,
                    onlyWhenHydrationFails = true,
                ),
                Family(
                    "a selection with one legal answer",
                    prompt(GREMessageType.SelectNreq)
                        .setSelectNReq(
                            SelectNReq
                                .newBuilder()
                                .setMinSel(1)
                                .setMaxSel(1)
                                .addIds(101),
                        ).build(),
                    "select_n",
                    ClientMessageType.SelectNresp,
                    null,
                ),
                Family(
                    "a counter selection with one legal answer",
                    counterPrompt(AllowCancel.No_a526),
                    "select_counters",
                    ClientMessageType.SelectCountersResp_097b,
                    listOf(101),
                ),
                Family(
                    "a search with one legal answer",
                    prompt(GREMessageType.SearchReq_695e)
                        .setSearchReq(
                            SearchReq
                                .newBuilder()
                                .setMinFind(1)
                                .setMaxFind(1)
                                .addItemsSought(101),
                        ).build(),
                    "search",
                    ClientMessageType.SearchResp_097b,
                    listOf(101),
                ),
            )

        test("a required attack goes at the player the request offers") {
            val prompt = attackPrompt(attackRow(requiredAttacker, mustAttack = true, recipient = seat3Recipient))
            val response = SnapshotConsult.consult(unbuildableBoard(), prompt, 1, repo)
            val bytes =
                response.blind
                    .shouldNotBeNull()
                    .responses
                    .single()
                    .chunked(2) { it.toString().toInt(16).toByte() }
                    .toByteArray()
            ClientToGREMessage
                .parseFrom(bytes)
                .declareAttackersResp.selectedAttackersList
                .map { it.selectedDamageRecipient.playerSystemSeatId } shouldBe listOf(3)
        }

        for ((boardName, board, reasonPrefix) in listOf(
            Triple("a board that fails hydration", ::unbuildableBoard, "snapshot unavailable: hydration failed at project"),
            Triple("a board verification grades unsafe", ::unverifiableBoard, "snapshot unavailable: attachments:mismatch"),
        )) {
            for (family in families.filter { board == ::unbuildableBoard || !it.onlyWhenHydrationFails }) {
                test("$boardName: ${family.name} blind") {
                    val response = SnapshotConsult.consult(board(), family.prompt, 1, repo)

                    assertSoftly {
                        response.proposal.intent shouldBe "unrealizable"
                        response.fidelity.grade shouldBe "unsafe"
                        response.fidelity.delivery shouldBe "unavailable"
                        val blind = response.blind.shouldNotBeNull()
                        blind.intent shouldBe family.intent
                        family.responseIds?.let { blind.responseIds shouldBe it }
                        blind.promptKey shouldBe "$gsId:$respId"
                        blind.reason.shouldNotBeNull().shouldStartWith("blind: answered from the request alone; $reasonPrefix")
                        blind.responses.map { hex ->
                            val bytes = ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
                            ClientToGREMessage.parseFrom(bytes).type
                        } shouldBe listOf(family.responseType)
                    }
                }
            }

            test("$boardName: a target choice gets no blind answer") {
                val targets =
                    prompt(GREMessageType.SelectTargetsReq_695e)
                        .setSelectTargetsReq(
                            SelectTargetsReq
                                .newBuilder()
                                .setSourceId(101)
                                .addTargets(
                                    TargetSelection
                                        .newBuilder()
                                        .setTargetIdx(1)
                                        .setMinTargets(1)
                                        .setMaxTargets(1),
                                ),
                        ).build()

                val response = SnapshotConsult.consult(board(), targets, 1, repo)

                response.fidelity.grade shouldBe "unsafe"
                response.blind.shouldBeNull()
            }

            test("$boardName: a counter selection the request lets the seat decline gets no blind answer") {
                SnapshotConsult.consult(board(), counterPrompt(AllowCancel.Continue), 1, repo).blind.shouldBeNull()
            }

            test("$boardName: a selection with a choice gets no blind answer") {
                val selection =
                    prompt(GREMessageType.SelectNreq)
                        .setSelectNReq(
                            SelectNReq
                                .newBuilder()
                                .setMinSel(1)
                                .setMaxSel(1)
                                .addIds(201)
                                .addIds(101),
                        ).build()

                SnapshotConsult.consult(board(), selection, 1, repo).blind.shouldBeNull()
            }

            for ((case, attackers) in listOf(
                "attack requirements the request does not name" to attackPrompt(attackRow(502), requirements = true),
                "a required attacker that cannot attack a player" to
                    attackPrompt(attackRow(requiredAttacker, mustAttack = true, recipient = creatureRecipient)),
                "a required attacker offered several players" to
                    attackPrompt(attackRow(requiredAttacker, mustAttack = true).addLegalDamageRecipients(seat3Recipient)),
                "a required attack that costs mana" to
                    attackPrompt(attackRow(requiredAttacker, mustAttack = true))
                        .toBuilder()
                        .apply {
                            declareAttackersReqBuilder.addManaCost(ManaRequirement.newBuilder().addColor(ManaColor.Generic).setCount(2))
                        }.build(),
                "a declaration the request does not let submit" to attackPrompt(attackRow(502, declared = true), canSubmit = false),
            )) {
                test("$boardName: $case gets no blind answer") {
                    SnapshotConsult.consult(board(), attackers, 1, repo).blind.shouldBeNull()
                }
            }

            for ((case, blockers) in listOf(
                "block requirements the request does not name" to blockPrompt(blockRow(701)),
                "a block the request does not require" to blockPrompt(blockRow(701, blocking = requiredAttacker), requirements = false),
                "a required block that costs mana" to
                    blockPrompt(blockRow(701, mustBlock = true))
                        .toBuilder()
                        .apply {
                            declareBlockersReqBuilder.addManaCost(ManaRequirement.newBuilder().addColor(ManaColor.Generic).setCount(2))
                        }.build(),
            )) {
                test("$boardName: $case gets no blind answer") {
                    SnapshotConsult.consult(board(), blockers, 1, repo).blind.shouldBeNull()
                }
            }

            test("$boardName: a damage assignment without a full prefill gets no blind answer") {
                val unassigned =
                    prompt(GREMessageType.AssignDamageReq_695e)
                        .setAssignDamageReq(
                            AssignDamageReq.newBuilder().addDamageAssigners(
                                DamageAssigner
                                    .newBuilder()
                                    .setInstanceId(201)
                                    .setTotalDamage(2)
                                    .addAssignments(DamageAssignment.newBuilder().setInstanceId(101).setMinDamage(2)),
                            ),
                        ).build()

                SnapshotConsult.consult(board(), unassigned, 1, repo).blind.shouldBeNull()
            }
        }
    })

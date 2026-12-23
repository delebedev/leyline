package leyline.copilot

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.UnitTag
import leyline.bridge.bootstrap.ForgeCatalog
import leyline.game.mapping.ZoneIds
import leyline.testkit.londonMulligan
import leyline.testkit.piles
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq
import wotc.mtgo.gre.external.messaging.Messages.AllowFailToFind
import wotc.mtgo.gre.external.messaging.Messages.Attacker
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionReq
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionsReq
import wotc.mtgo.gre.external.messaging.Messages.DamageRecType
import wotc.mtgo.gre.external.messaging.Messages.DamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.DeclareAttackersReq
import wotc.mtgo.gre.external.messaging.Messages.DeclareBlockersReq
import wotc.mtgo.gre.external.messaging.Messages.EffectCostReq
import wotc.mtgo.gre.external.messaging.Messages.EffectCostType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.Group
import wotc.mtgo.gre.external.messaging.Messages.GroupReq
import wotc.mtgo.gre.external.messaging.Messages.GroupSpecification
import wotc.mtgo.gre.external.messaging.Messages.GroupType
import wotc.mtgo.gre.external.messaging.Messages.GroupingContext
import wotc.mtgo.gre.external.messaging.Messages.GroupingStyle
import wotc.mtgo.gre.external.messaging.Messages.ModalOption
import wotc.mtgo.gre.external.messaging.Messages.ModalReq
import wotc.mtgo.gre.external.messaging.Messages.OptionContext
import wotc.mtgo.gre.external.messaging.Messages.OptionalActionMessage
import wotc.mtgo.gre.external.messaging.Messages.Prompt
import wotc.mtgo.gre.external.messaging.Messages.PromptParameter
import wotc.mtgo.gre.external.messaging.Messages.SearchFromGroupsReq
import wotc.mtgo.gre.external.messaging.Messages.SelectNReq
import wotc.mtgo.gre.external.messaging.Messages.SelectionContext
import wotc.mtgo.gre.external.messaging.Messages.SelectionListType
import wotc.mtgo.gre.external.messaging.Messages.StaticList
import wotc.mtgo.gre.external.messaging.Messages.StringInputReq
import wotc.mtgo.gre.external.messaging.Messages.SubZoneType
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/** Pins typed advisor failure visibility without requiring a live Forge game. */
@Suppress("MissingAssertSoftly", "LargeClass") // One advisor fixture covers every prompt family the advisor answers.
class PromptDecisionAdvisorTest :
    FunSpec({
        tags(UnitTag)

        beforeSpec { ForgeCatalog.initializeLocalization() }

        test("a trigger order is answered with the automatic order, without consulting Forge AI") {
            val advisor = PromptDecisionAdvisor(ForgeAiPolicy({ error("unused") }, leyline.bridge.types.SeatId(1)))
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.SelectNreq)
                    .setSelectNReq(
                        SelectNReq
                            .newBuilder()
                            .setContext(SelectionContext.TriggeredAbility_c799)
                            .setOptionContext(OptionContext.Stacking)
                            .setMinSel(1)
                            .setMaxSel(2)
                            .addAllIds(listOf(120, 121)),
                    ).build()
            val chosen = advisor.decide(prompt).shouldBeInstanceOf<PromptDecisionResult.Chosen>()
            assertSoftly {
                chosen.decision shouldBe DefaultDecisions.automaticTriggerOrder
                chosen.source shouldBe PromptDecisionSource.Default
            }
        }

        test("a consult that fails before Forge AI is asked does not report it as asked") {
            val advisor = PromptDecisionAdvisor(ForgeAiPolicy({ error("no game") }, leyline.bridge.types.SeatId(1)))
            val prompt = GREToClientMessage.newBuilder().setType(GREMessageType.DeclareAttackersReq_695e).build()
            val failed = advisor.decide(prompt).shouldBeInstanceOf<PromptDecisionResult.Unavailable>()
            assertSoftly {
                failed.reason shouldBe PromptUnavailableReason.ConsultFailed
                failed.forgeAiAttempted shouldBe false
            }
        }

        test("an optional request defaults to yes") {
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.OptionalActionMessage_695e)
                    .setOptionalActionMessage(OptionalActionMessage.newBuilder().setSourceId(100))
                    .build()
            PromptDecisionAdvisor(ForgeAiPolicy({ error("unused") }, leyline.bridge.types.SeatId(1)))
                .decide(prompt)
                .shouldBeInstanceOf<PromptDecisionResult.Chosen>()
                .decision shouldBe DefaultDecisions.optionalAction(accept = true)
        }

        test("an opening-hand actions request takes the default put, or passes when none is left") {
            val put =
                Action
                    .newBuilder()
                    .setActionType(ActionType.OpeningHandAction)
                    .setInstanceId(100)
                    .setAbilityGrpId(175903)
                    .build()
            val reveal =
                Action
                    .newBuilder()
                    .setActionType(ActionType.OpeningHandAction)
                    .setInstanceId(101)
                    .setAbilityGrpId(7)
                    .build()
            val pass = Action.newBuilder().setActionType(ActionType.Pass).build()
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.ActionsAvailableReq_695e)
                    .setActionsAvailableReq(
                        ActionsAvailableReq
                            .newBuilder()
                            .addActions(put)
                            .addActions(reveal)
                            .addActions(pass),
                    ).build()

            fun answer(default: Action?) =
                PromptDecisionAdvisor(ForgeAiPolicy({ error("unused") }, leyline.bridge.types.SeatId(1))) { default }
                    .decide(prompt)
                    .shouldBeInstanceOf<PromptDecisionResult.Chosen>()
                    .decision
            assertSoftly {
                answer(put) shouldBe SimDecision.PerformAction(put)
                answer(null) shouldBe SimDecision.PassPriority
                // The request alone does not say which action is a put, so a blind consult leaves it to the server default.
                BlindDecisions.decide(prompt) shouldBe null
            }
        }

        test("unknown prompt is unavailable with an explicit unsupported reason") {
            val advisor = PromptDecisionAdvisor(ForgeAiPolicy({ error("unused") }, leyline.bridge.types.SeatId(1)))

            val result =
                advisor.decide(
                    wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
                        .getDefaultInstance(),
                )

            val unavailable = result.shouldBeInstanceOf<PromptDecisionResult.Unavailable>()
            unavailable.reason shouldBe PromptUnavailableReason.UnsupportedPrompt
            unavailable.detail shouldBe "no advisor route for None_aa0d"
        }

        test("Forge AI weighs a restricted card-color list like the complete color list") {
            val policy = ForgeAiPolicy({ error("unused") }, leyline.bridge.types.SeatId(1))

            fun prompt(ids: List<Int>): GREToClientMessage =
                GREToClientMessage
                    .newBuilder()
                    .setSelectNReq(
                        SelectNReq
                            .newBuilder()
                            .setListType(SelectionListType.StaticSubset)
                            .setStaticList(StaticList.CardColors)
                            .setMinSel(1)
                            .setMaxSel(1)
                            .addAllIds(ids),
                    ).build()

            policy.canChooseStaticColorSelectN(prompt(listOf(2, 3, 4, 5))) shouldBe true
            policy.canChooseStaticColorSelectN(prompt(emptyList())) shouldBe false
        }

        test("card-name prompt names the first candidate and leaves a rejected name to the host") {
            val advisor = PromptDecisionAdvisor(ForgeAiPolicy({ error("unused") }, leyline.bridge.types.SeatId(1)))
            val fresh =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.StringInputReq_695e)
                    .setStringInputReq(StringInputReq.newBuilder().setSourceId(7))
                    .build()
            val rejected =
                fresh
                    .toBuilder()
                    .setPrompt(Prompt.newBuilder().addParameters(PromptParameter.newBuilder().setParameterName("validationError")))
                    .build()

            advisor.decide(fresh).shouldBeInstanceOf<PromptDecisionResult.Chosen>().decision shouldBe SimDecision.CardName("Grizzly Bears")
            advisor.decide(rejected).shouldBeInstanceOf<PromptDecisionResult.Unavailable>().reason shouldBe
                PromptUnavailableReason.RejectedAttempt
        }

        test("an optional mana payment is paid with Forge's auto-tap plan") {
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.PayCostsReq_695e)
                    .setAllowCancel(wotc.mtgo.gre.external.messaging.Messages.AllowCancel.Continue)
                    .setPrompt(Prompt.newBuilder().setPromptId(11))
                    .setPayCostsReq(
                        wotc.mtgo.gre.external.messaging.Messages.PayCostsReq
                            .newBuilder()
                            .setAutoTapActionsReq(
                                wotc.mtgo.gre.external.messaging.Messages.AutoTapActionsAvailableReq
                                    .newBuilder()
                                    .addAutoTapSolutions(
                                        wotc.mtgo.gre.external.messaging.Messages.AutoTapSolution
                                            .getDefaultInstance(),
                                    ),
                            ),
                    ).build()
            val chosen =
                PromptDecisionAdvisor(ForgeAiPolicy({ error("unused") }, leyline.bridge.types.SeatId(1)))
                    .decide(prompt)
                    .shouldBeInstanceOf<PromptDecisionResult.Chosen>()
            assertSoftly {
                chosen.decision shouldBe SimDecision.AutoTapPayment(0)
                chosen.source shouldBe PromptDecisionSource.Default
            }
        }

        test("forced effect cost remains payable without reconstructed Forge cost context") {
            val advisor = PromptDecisionAdvisor(ForgeAiPolicy({ error("no live cost context") }, leyline.bridge.types.SeatId(1)))
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.PayCostsReq_695e)
                    .setPayCostsReq(
                        wotc.mtgo.gre.external.messaging.Messages.PayCostsReq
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
                                            .setMinWeight(Int.MIN_VALUE)
                                            .setMaxWeight(Int.MAX_VALUE)
                                            .addIds(226)
                                            .addWeights(1),
                                    ),
                            ),
                    ).build()

            val chosen = advisor.decide(prompt).shouldBeInstanceOf<PromptDecisionResult.Chosen>()
            chosen.source shouldBe PromptDecisionSource.Default
            chosen.forgeAiAttempted shouldBe false
            chosen.decision shouldBe SimDecision.EffectCost(listOf(226))
        }

        test("effect costs without a forced prompt answer remain unavailable") {
            val advisor = PromptDecisionAdvisor(ForgeAiPolicy({ error("no live cost context") }, leyline.bridge.types.SeatId(1)))

            fun prompt(selection: SelectNReq): GREToClientMessage =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.PayCostsReq_695e)
                    .setPayCostsReq(
                        wotc.mtgo.gre.external.messaging.Messages.PayCostsReq
                            .newBuilder()
                            .setEffectCostReq(
                                EffectCostReq
                                    .newBuilder()
                                    .setEffectCostType(EffectCostType.Select_a59c)
                                    .setCostSelection(selection),
                            ),
                    ).build()

            val strategic =
                prompt(
                    SelectNReq
                        .newBuilder()
                        .setMinSel(1)
                        .setMaxSel(1)
                        .setMinWeight(Int.MIN_VALUE)
                        .setMaxWeight(Int.MAX_VALUE)
                        .addIds(226)
                        .addIds(227)
                        .build(),
                )
            advisor.decide(strategic).shouldBeInstanceOf<PromptDecisionResult.Unavailable>().reason shouldBe
                PromptUnavailableReason.NoForgeChoice

            val incompleteWeights =
                prompt(
                    SelectNReq
                        .newBuilder()
                        .setMinSel(1)
                        .setMaxSel(1)
                        .setMinWeight(1)
                        .setMaxWeight(1)
                        .addIds(226)
                        .addWeights(1)
                        .addWeights(1)
                        .build(),
                )
            advisor.decide(incompleteWeights).shouldBeInstanceOf<PromptDecisionResult.Unavailable>().reason shouldBe
                PromptUnavailableReason.NoForgeChoice
        }

        test("grouped search that offers no groups finds nothing when failing to find is allowed") {
            val advisor = PromptDecisionAdvisor(ForgeAiPolicy({ error("unused") }, leyline.bridge.types.SeatId(1)))

            fun noGroups(allowFailToFind: AllowFailToFind) =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.SearchFromGroupsReq_695e)
                    .setSearchFromGroupsReq(
                        SearchFromGroupsReq
                            .newBuilder()
                            .addZonesToSearch(ZoneIds.P1_LIBRARY)
                            .setGroupingStyle(GroupingStyle.SingleGroup)
                            .setAllowFailToFind(allowFailToFind),
                    ).build()

            advisor.decide(noGroups(AllowFailToFind.Any)).shouldBeInstanceOf<PromptDecisionResult.Chosen>().decision shouldBe
                SimDecision.GroupedSearchFindNothing
            advisor.decide(noGroups(AllowFailToFind.None_a8f7)).shouldBeInstanceOf<PromptDecisionResult.Unavailable>()
            val mustFind =
                noGroups(AllowFailToFind.Any).toBuilder().apply { searchFromGroupsReqBuilder.minFind = 1 }.build()
            advisor.decide(mustFind).shouldBeInstanceOf<PromptDecisionResult.Unavailable>()
        }

        test("grouped search that offers a group picks from it rather than finding nothing") {
            val advisor = PromptDecisionAdvisor(ForgeAiPolicy({ error("unused") }, leyline.bridge.types.SeatId(1)))
            val offered =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.SearchFromGroupsReq_695e)
                    .setSearchFromGroupsReq(
                        SearchFromGroupsReq
                            .newBuilder()
                            .setMaxFind(1)
                            .setAllowFailToFind(AllowFailToFind.Any)
                            .addGroups(
                                Group
                                    .newBuilder()
                                    .setGroupId(7)
                                    .setMaxSelect(1)
                                    .addIds(101),
                            ),
                    ).build()

            advisor.decide(offered).shouldBeInstanceOf<PromptDecisionResult.Chosen>().decision shouldBe
                SimDecision.GroupedSearch(7, listOf(101), 1)
            PromptDecisionValidator.isValid(offered, SimDecision.GroupedSearchFindNothing) shouldBe false
        }

        test("grouped search that needs more cards than any group holds finds one row per group") {
            val advisor = PromptDecisionAdvisor(ForgeAiPolicy({ error("unused") }, leyline.bridge.types.SeatId(1)))

            fun oneCardGroups(
                ids: List<Int>,
                allowFailToFind: AllowFailToFind = AllowFailToFind.Zero,
            ) = GREToClientMessage
                .newBuilder()
                .setType(GREMessageType.SearchFromGroupsReq_695e)
                .setSearchFromGroupsReq(
                    SearchFromGroupsReq
                        .newBuilder()
                        .setMinFind(4)
                        .setMaxFind(4)
                        .setGroupingStyle(GroupingStyle.SingleGroup)
                        .setAllowFailToFind(allowFailToFind)
                        .addAllGroups(
                            ids.mapIndexed { index, id ->
                                Group
                                    .newBuilder()
                                    .setGroupId(5004 + index)
                                    .setMaxSelect(1)
                                    .addIds(id)
                                    .build()
                            },
                        ),
                ).build()

            fun rows(ids: List<Int>) =
                SimDecision.GroupedSearchAcrossGroups(
                    ids.mapIndexed {
                        index,
                        id,
                        ->
                        SimDecision.GroupedSearch(5004 + index, listOf(id), 1)
                    },
                )

            val exactlyFour = advisor.decide(oneCardGroups(listOf(428, 400, 423, 387))).shouldBeInstanceOf<PromptDecisionResult.Chosen>()
            exactlyFour.decision shouldBe rows(listOf(428, 400, 423, 387))
            exactlyFour.note shouldBe null

            val five = advisor.decide(oneCardGroups(listOf(273, 248, 267, 278, 290))).shouldBeInstanceOf<PromptDecisionResult.Chosen>()
            five.decision shouldBe rows(listOf(273, 248, 267, 278))
            five.note shouldBe "unconsidered: the first offered groups in request order; no choice was weighed"

            val three = oneCardGroups(listOf(369, 351, 359))
            val allThree = advisor.decide(three).shouldBeInstanceOf<PromptDecisionResult.Chosen>()
            allThree.decision shouldBe rows(listOf(369, 351, 359))
            allThree.note shouldBe null
            PromptDecisionValidator.isValid(three, rows(listOf(369, 351))) shouldBe false

            advisor
                .decide(oneCardGroups(listOf(369, 351, 359), AllowFailToFind.None_a8f7))
                .shouldBeInstanceOf<PromptDecisionResult.Unavailable>()

            val anyShort = oneCardGroups(listOf(369, 351, 359), AllowFailToFind.Any)
            advisor.decide(anyShort).shouldBeInstanceOf<PromptDecisionResult.Chosen>().decision shouldBe rows(listOf(369, 351, 359))
            PromptDecisionValidator.isValid(anyShort, rows(listOf(369, 351))) shouldBe true

            val single = oneCardGroups(listOf(369))
            advisor.decide(single).shouldBeInstanceOf<PromptDecisionResult.Chosen>().decision shouldBe rows(listOf(369))

            val oneNonEmpty =
                oneCardGroups(listOf(369, 351))
                    .toBuilder()
                    .apply { searchFromGroupsReqBuilder.getGroupsBuilder(1).clearIds() }
                    .build()
            advisor.decide(oneNonEmpty).shouldBeInstanceOf<PromptDecisionResult.Chosen>().decision shouldBe rows(listOf(369))

            // The across-groups answer is defined for SingleGroup only.
            val otherStyle =
                oneCardGroups(listOf(428, 400, 423, 387))
                    .toBuilder()
                    .apply { searchFromGroupsReqBuilder.groupingStyle = GroupingStyle.AllGroups }
                    .build()
            DefaultDecisions.noGroupSuppliesMinFind(otherStyle.searchFromGroupsReq) shouldBe false
            PromptDecisionValidator.isValid(otherStyle, rows(listOf(428, 400, 423, 387))) shouldBe false
        }

        test("the single-group default names no more cards than maxFind") {
            val req =
                SearchFromGroupsReq
                    .newBuilder()
                    .setMinFind(1)
                    .setMaxFind(1)
                    .setGroupingStyle(GroupingStyle.SingleGroup)
                    .addGroups(
                        Group
                            .newBuilder()
                            .setGroupId(7)
                            .setMaxSelect(2)
                            .addIds(101)
                            .addIds(102),
                    )
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(
                        GREMessageType.SearchFromGroupsReq_695e,
                    ).setSearchFromGroupsReq(req)
                    .build()

            DefaultDecisions.groupedSearch(prompt) shouldBe SimDecision.GroupedSearch(7, listOf(101), 2)
        }

        test("grouped search across groups rejects rows a single group could answer or the request did not offer") {
            val wideGroup =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.SearchFromGroupsReq_695e)
                    .setSearchFromGroupsReq(
                        SearchFromGroupsReq
                            .newBuilder()
                            .setMinFind(2)
                            .setMaxFind(2)
                            .setGroupingStyle(GroupingStyle.SingleGroup)
                            .addGroups(
                                Group
                                    .newBuilder()
                                    .setGroupId(7)
                                    .setMaxSelect(2)
                                    .addIds(101)
                                    .addIds(102),
                            ).addGroups(
                                Group
                                    .newBuilder()
                                    .setGroupId(8)
                                    .setMaxSelect(1)
                                    .addIds(103),
                            ),
                    ).build()
            val across =
                SimDecision.GroupedSearchAcrossGroups(
                    listOf(SimDecision.GroupedSearch(7, listOf(101), 2), SimDecision.GroupedSearch(8, listOf(103), 1)),
                )
            PromptDecisionValidator.isValid(wideGroup, across) shouldBe false

            val narrow =
                wideGroup
                    .toBuilder()
                    .apply {
                        searchFromGroupsReqBuilder
                            .getGroupsBuilder(0)
                            .setMaxSelect(1)
                            .clearIds()
                            .addIds(101)
                    }.build()
            PromptDecisionValidator.isValid(narrow, across.copy(rows = across.rows.map { it.copy(maxSelect = 1) })) shouldBe true
            PromptDecisionValidator.isValid(
                narrow,
                SimDecision.GroupedSearchAcrossGroups(
                    listOf(SimDecision.GroupedSearch(7, listOf(101), 1), SimDecision.GroupedSearch(7, listOf(103), 1)),
                ),
            ) shouldBe false
        }

        test("a London mulligan Forge AI cannot weigh puts the last cards on the bottom, marked") {
            val advisor = PromptDecisionAdvisor(ForgeAiPolicy({ error("no game") }, leyline.bridge.types.SeatId(1)))
            val chosen = advisor.decide(londonMulligan((101..107).toList(), bottom = 2)).shouldBeInstanceOf<PromptDecisionResult.Chosen>()

            chosen.decision shouldBe
                SimDecision.GroupRows(
                    listOf(
                        SimDecision.GroupRow((101..105).toList(), ZoneType.Hand, SubZoneType.Top),
                        SimDecision.GroupRow(listOf(106, 107), ZoneType.Library, SubZoneType.Bottom),
                    ),
                    GroupType.Ordered,
                )
            chosen.note shouldBe "unconsidered: the last cards of the hand go to the bottom; no choice was weighed"
        }

        test("a piles split Forge AI cannot weigh puts every card in the first pile, marked") {
            val advisor = PromptDecisionAdvisor(ForgeAiPolicy({ error("no game") }, leyline.bridge.types.SeatId(1)))
            val chosen = advisor.decide(piles(listOf(172, 175, 176, 173, 174))).shouldBeInstanceOf<PromptDecisionResult.Chosen>()

            chosen.decision shouldBe
                SimDecision.GroupRows(
                    listOf(
                        SimDecision.GroupRow(listOf(172, 175, 176, 173, 174), ZoneType.None_a5ce, SubZoneType.None_a455),
                        SimDecision.GroupRow(emptyList(), ZoneType.None_a5ce, SubZoneType.None_a455),
                    ),
                    GroupType.Arbitrary,
                    choiceRow = 0,
                )
            chosen.note shouldBe "unconsidered: every card in the first pile; no choice was weighed"
        }

        test("a chosen pile goes in the face-down specification's row") {
            val faceDownFirst = piles(listOf(172, 175, 176))
            DefaultDecisions.pileRows(faceDownFirst.groupReq, listOf(175)).rows.map { it.instanceIds } shouldBe
                listOf(listOf(175), listOf(172, 176))

            val faceDownSecond =
                faceDownFirst
                    .toBuilder()
                    .apply {
                        groupReqBuilder.getGroupSpecsBuilder(0).isFacedown = false
                        groupReqBuilder.getGroupSpecsBuilder(1).isFacedown = true
                    }.build()
            DefaultDecisions.pileRows(faceDownSecond.groupReq, listOf(175)).rows.map { it.instanceIds } shouldBe
                listOf(listOf(172, 176), listOf(175))
        }

        test("a mode choice validates repeats only when allowed and weights against a weighted budget") {
            fun modal(build: ModalReq.Builder.() -> Unit) =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.CastingTimeOptionsReq_695e)
                    .setCastingTimeOptionsReq(
                        CastingTimeOptionsReq.newBuilder().addCastingTimeOptionReq(
                            CastingTimeOptionReq
                                .newBuilder()
                                .setCtoId(2)
                                .setCastingTimeOptionType(CastingTimeOptionType.Modal_a7b4)
                                .setModalReq(ModalReq.newBuilder().apply(build)),
                        ),
                    ).build()

            fun choice(vararg grpIds: Int) = SimDecision.ModalChoice(ctoId = 2, selectedGrpIds = grpIds.toList())
            val two = { b: ModalReq.Builder ->
                b.addModalOptions(ModalOption.newBuilder().setGrpId(42_001).setWeight(1))
                b.addModalOptions(ModalOption.newBuilder().setGrpId(42_003).setWeight(3))
            }
            val repeatable =
                modal {
                    two(this)
                    setMinSel(3).setMaxSel(3).repeatedSelectAllowed = true
                }
            val distinctOnly =
                modal {
                    two(this)
                    setMinSel(2).maxSel = 2
                }
            val weighted =
                modal {
                    two(this)
                    setMaxSel(5).setRepeatedSelectAllowed(true).isWeighted = true
                }
            assertSoftly {
                PromptDecisionValidator.isValid(repeatable, DefaultDecisions.castingTimeOptions(repeatable)) shouldBe true
                PromptDecisionValidator.isValid(distinctOnly, choice(42_001, 42_001)) shouldBe false
                PromptDecisionValidator.isValid(weighted, choice(42_003, 42_001, 42_001)) shouldBe true
                PromptDecisionValidator.isValid(weighted, choice(42_003, 42_003)) shouldBe false
            }
        }

        test("group rows must partition the cards under each specification's labels and bounds") {
            val prompt = londonMulligan((101..107).toList(), bottom = 1)
            val valid = DefaultDecisions.twoRows(prompt.groupReq, listOf(103))
            PromptDecisionValidator.isValid(prompt, valid) shouldBe true
            PromptDecisionValidator.isValid(prompt, DefaultDecisions.twoRows(prompt.groupReq, listOf(103, 104))) shouldBe false
            // A repeated or stray pile id fails validation in either pile layout.
            val faceDownFirstPiles = piles(listOf(201, 202, 203))
            val faceDownSecondPiles =
                piles(listOf(201, 202, 203), faceDownFirst = false)
                    .toBuilder()
                    .apply {
                        groupReqBuilder.getGroupSpecsBuilder(1).isFacedown =
                            true
                    }.build()
            for (req in listOf(faceDownFirstPiles, faceDownSecondPiles)) {
                PromptDecisionValidator.isValid(req, DefaultDecisions.pileRows(req.groupReq, listOf(201, 201))) shouldBe false
                PromptDecisionValidator.isValid(req, DefaultDecisions.pileRows(req.groupReq, listOf(201, 999))) shouldBe false
                PromptDecisionValidator.isValid(req, DefaultDecisions.pileRows(req.groupReq, listOf(201))) shouldBe true
            }
            val split = DefaultDecisions.pileRows(faceDownFirstPiles.groupReq, listOf(201))
            PromptDecisionValidator.isValid(faceDownFirstPiles, split.copy(choiceRow = 2)) shouldBe false
            // The bottom row keeps the chosen order; the kept row keeps hand order.
            DefaultDecisions
                .twoRows(
                    londonMulligan((101..107).toList(), bottom = 2).groupReq,
                    listOf(107, 103),
                ).rows
                .map { it.instanceIds } shouldBe
                listOf(listOf(101, 102, 104, 105, 106), listOf(107, 103))
            PromptDecisionValidator.isValid(prompt, valid.copy(groupType = GroupType.Arbitrary)) shouldBe false
            PromptDecisionValidator.isValid(
                prompt,
                valid.copy(rows = listOf(valid.rows[0], valid.rows[1].copy(zoneType = ZoneType.Graveyard))),
            ) shouldBe false
            PromptDecisionValidator.isValid(
                prompt,
                valid.copy(rows = listOf(valid.rows[0].copy(instanceIds = valid.rows[0].instanceIds.drop(1)), valid.rows[1])),
            ) shouldBe false
        }

        test("prompt-derived decisions reject incomplete or constrained legal domains") {
            val groupedSearch =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.SearchFromGroupsReq_695e)
                    .setSearchFromGroupsReq(
                        SearchFromGroupsReq
                            .newBuilder()
                            .setMinFind(2)
                            .setMaxFind(2)
                            .addGroups(
                                Group
                                    .newBuilder()
                                    .setGroupId(7)
                                    .setMaxSelect(1)
                                    .addIds(101),
                            ),
                    ).build()
            PromptDecisionValidator.isValid(groupedSearch, DefaultDecisions.groupedSearch(groupedSearch)) shouldBe false

            val londonGroup =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.GroupReq_695e)
                    .setGroupReq(
                        GroupReq
                            .newBuilder()
                            .addAllInstanceIds((101..107).toList())
                            .addGroupSpecs(
                                GroupSpecification
                                    .newBuilder()
                                    .setLowerBound(6)
                                    .setUpperBound(6)
                                    .setZoneType(ZoneType.Hand)
                                    .setSubZoneType(SubZoneType.Top),
                            ).addGroupSpecs(
                                GroupSpecification
                                    .newBuilder()
                                    .setLowerBound(1)
                                    .setUpperBound(1)
                                    .setZoneType(ZoneType.Library)
                                    .setSubZoneType(SubZoneType.Bottom),
                            ).setContext(GroupingContext.LondonMulligan),
                    ).build()
            PromptDecisionValidator.isValid(londonGroup, DefaultDecisions.group(londonGroup)) shouldBe false

            val requiredBlock =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.DeclareBlockersReq_695e)
                    .setDeclareBlockersReq(DeclareBlockersReq.newBuilder().setHasRequirements(true))
                    .build()
            PromptDecisionValidator.isValid(requiredBlock, SimDecision.DeclareNoBlockers) shouldBe false

            val requiredCastingChoice =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.CastingTimeOptionsReq_695e)
                    .setCastingTimeOptionsReq(
                        CastingTimeOptionsReq
                            .newBuilder()
                            .addCastingTimeOptionReq(
                                CastingTimeOptionReq
                                    .newBuilder()
                                    .setCtoId(2)
                                    .setCastingTimeOptionType(CastingTimeOptionType.ChooseOrCost)
                                    .setIsRequired(true),
                            ),
                    ).build()
            PromptDecisionValidator.isValid(requiredCastingChoice, SimDecision.OptionalCost.DECLINE) shouldBe false
            PromptDecisionValidator.isValid(requiredCastingChoice, SimDecision.OptionalCost(2, CastingTimeOptionType.Kicker)) shouldBe false
        }

        test("passing and declaring attackers validate against the request's offers") {
            fun actions(vararg types: ActionType): GREToClientMessage =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.ActionsAvailableReq_695e)
                    .setActionsAvailableReq(
                        ActionsAvailableReq.newBuilder().addAllActions(types.map { Action.newBuilder().setActionType(it).build() }),
                    ).build()
            PromptDecisionValidator.isValid(actions(ActionType.Play_add3, ActionType.Pass), SimDecision.PassPriority) shouldBe true
            PromptDecisionValidator.isValid(actions(ActionType.Play_add3), SimDecision.PassPriority) shouldBe false

            val opponent = DamageRecipient.newBuilder().setType(DamageRecType.Player_a0e5).setPlayerSystemSeatId(2)

            fun attackers(
                selectedRequired: Boolean,
                canSubmit: Boolean = true,
                hasRequirements: Boolean = true,
                mustAttack: Boolean = true,
            ): GREToClientMessage =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.DeclareAttackersReq_695e)
                    .setDeclareAttackersReq(
                        DeclareAttackersReq
                            .newBuilder()
                            .setHasRequirements(hasRequirements)
                            .setCanSubmitAttackers(canSubmit)
                            .addAttackers(
                                Attacker
                                    .newBuilder()
                                    .setAttackerInstanceId(501)
                                    .setMustAttack(mustAttack)
                                    .addLegalDamageRecipients(opponent)
                                    .apply { if (selectedRequired) setSelectedDamageRecipient(opponent) },
                            ).addAttackers(
                                Attacker
                                    .newBuilder()
                                    .setAttackerInstanceId(502)
                                    .addLegalDamageRecipients(
                                        DamageRecipient.newBuilder().setType(DamageRecType.PlanesWalker).setPlaneswalkerInstanceId(601),
                                    ),
                            ),
                    ).build()
            PromptDecisionValidator.isValid(attackers(false), SimDecision.DeclareAttackers(listOf(501))) shouldBe true
            PromptDecisionValidator.isValid(attackers(false), SimDecision.DeclareAttackers(listOf(999))) shouldBe false
            PromptDecisionValidator.isValid(attackers(false), SimDecision.DeclareAttackers(listOf(501, 501))) shouldBe false
            // The response names the opponent, which this attacker cannot attack.
            PromptDecisionValidator.isValid(attackers(false), SimDecision.DeclareAttackers(listOf(502))) shouldBe false
            PromptDecisionValidator.isValid(attackers(false), SimDecision.SubmitAttackers) shouldBe false
            PromptDecisionValidator.isValid(attackers(true), SimDecision.SubmitAttackers) shouldBe true
            PromptDecisionValidator.isValid(attackers(true, canSubmit = false), SimDecision.SubmitAttackers) shouldBe false
            PromptDecisionValidator.isValid(attackers(false, mustAttack = false), SimDecision.SubmitAttackers) shouldBe false
        }
    })

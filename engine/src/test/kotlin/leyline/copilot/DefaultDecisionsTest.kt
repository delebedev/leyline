package leyline.copilot

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.UnitTag
import leyline.bridge.types.SeatId
import leyline.testkit.londonMulligan
import leyline.testkit.piles
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionReq
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionsReq
import wotc.mtgo.gre.external.messaging.Messages.DistributionReq
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.Group
import wotc.mtgo.gre.external.messaging.Messages.GroupingContext
import wotc.mtgo.gre.external.messaging.Messages.IdType
import wotc.mtgo.gre.external.messaging.Messages.ModalOption
import wotc.mtgo.gre.external.messaging.Messages.ModalReq
import wotc.mtgo.gre.external.messaging.Messages.NumericInputReq
import wotc.mtgo.gre.external.messaging.Messages.NumericInputType
import wotc.mtgo.gre.external.messaging.Messages.OptionContext
import wotc.mtgo.gre.external.messaging.Messages.OrderingType
import wotc.mtgo.gre.external.messaging.Messages.ReplacementEffect
import wotc.mtgo.gre.external.messaging.Messages.SearchFromGroupsReq
import wotc.mtgo.gre.external.messaging.Messages.SelectNReq
import wotc.mtgo.gre.external.messaging.Messages.SelectionContext

class DefaultDecisionsTest :
    FunSpec({
        tags(UnitTag)

        test("the default pays little for X and the least for an amount the player gives away") {
            fun answer(type: NumericInputType) =
                DefaultDecisions.numericInput(
                    GREToClientMessage
                        .newBuilder()
                        .setNumericInputReq(NumericInputReq.newBuilder().setNumericInputType(type).setMaxValue(5))
                        .build(),
                )
            answer(NumericInputType.ChooseX_ad80) shouldBe SimDecision.NumericInput(3)
            answer(NumericInputType.ChooseAnyAmount) shouldBe SimDecision.NumericInput(0)
        }

        test("a trigger order is left to the game, and both the automatic answer and a manual pick are valid") {
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.SelectNreq)
                    .setSelectNReq(
                        SelectNReq
                            .newBuilder()
                            .setContext(SelectionContext.TriggeredAbility_c799)
                            .setOptionContext(OptionContext.Stacking)
                            .setIdType(IdType.InstanceId_ab2c)
                            .setMinSel(1)
                            .setMaxSel(2)
                            .addAllIds(listOf(120, 121)),
                    ).build()
            assertSoftly {
                DefaultDecisions.selectN(prompt) shouldBe SimDecision.SelectN(listOf(0), OrderingType.OrderArbitraryOnce)
                PromptDecisionValidator.isValid(prompt, DefaultDecisions.selectN(prompt)) shouldBe true
                PromptDecisionValidator.isValid(prompt, SimDecision.SelectN(listOf(0), OrderingType.OrderArbitraryAlways)) shouldBe true
                PromptDecisionValidator.isValid(prompt, SimDecision.SelectN(listOf(121))) shouldBe true
                PromptDecisionValidator.isValid(prompt, SimDecision.SelectN(listOf(0))) shouldBe false
                PromptDecisionValidator.isValid(prompt, SimDecision.SelectN(listOf(121), OrderingType.OrderArbitraryOnce)) shouldBe false
            }
        }

        fun distributionPrompt(
            total: Int,
            minPerTarget: Int,
            targets: List<Int>,
        ) = GREToClientMessage
            .newBuilder()
            .setType(GREMessageType.DistributionReq_695e)
            .setDistributionReq(
                DistributionReq
                    .newBuilder()
                    .setMinAmount(total)
                    .setMaxAmount(total)
                    .setMinPerTarget(minPerTarget)
                    .addAllTargetIds(targets)
                    .addAllValidSelectedTargetIds(targets),
            ).build()

        test("one selected target receives the full forced distribution") {
            DefaultDecisions.forcedDistribution(distributionPrompt(total = 3, minPerTarget = 1, targets = listOf(1))) shouldBe
                SimDecision.Distribution(mapOf(1 to 3))
        }

        test("selected targets receive their minimum when it exhausts the distribution") {
            DefaultDecisions.forcedDistribution(distributionPrompt(total = 2, minPerTarget = 1, targets = listOf(300, 361))) shouldBe
                SimDecision.Distribution(mapOf(300 to 1, 361 to 1))
        }

        test("a counter cost gathers its exact amount from the sources in order") {
            fun prompt(amount: Int) =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.PayCostsReq_695e)
                    .apply {
                        payCostsReqBuilder.effectCostReqBuilder.gatherReqBuilder.apply {
                            amountToGather = amount
                            listOf(300 to 3, 361 to 2, 370 to 4).forEach { (id, max) ->
                                addSourcesBuilder().setSourceId(id).setMaxAmount(max)
                            }
                        }
                    }.build()

            assertSoftly {
                DefaultDecisions.gatherCounters(prompt(4)) shouldBe SimDecision.GatherCounters(mapOf(300 to 3, 361 to 1))
                DefaultDecisions.gatherCounters(prompt(10)) shouldBe null
                BlindDecisions.decide(prompt(4)) shouldBe null
                BlindDecisions.decide(prompt(9)) shouldBe SimDecision.GatherCounters(mapOf(300 to 3, 361 to 2, 370 to 4))
                PromptDecisionAdvisor(ForgeAiPolicy({ error("no live cost context") }, SeatId(1)))
                    .decide(prompt(4))
                    .shouldBeInstanceOf<PromptDecisionResult.Chosen>()
                    .decision shouldBe SimDecision.GatherCounters(mapOf(300 to 3, 361 to 1))
            }
        }

        test("a card cost takes the first offered cards, by weight where cards count differently") {
            fun picks(
                minSel: Int,
                minWeight: Int,
                maxSel: Int = 3,
            ): List<Int>? {
                val prompt = GREToClientMessage.newBuilder().setType(GREMessageType.PayCostsReq_695e)
                prompt.payCostsReqBuilder.effectCostReqBuilder.costSelectionBuilder
                    .setMinSel(minSel)
                    .setMaxSel(maxSel)
                    .setMinWeight(minWeight)
                    .addAllIds(listOf(7, 8, 9))
                    .addAllWeights(listOf(1, 3, 2))
                return DefaultDecisions.firstEffectCost(prompt.build())?.selectedInstanceIds
            }
            assertSoftly {
                picks(minSel = 2, minWeight = Int.MIN_VALUE) shouldBe listOf(7, 8)
                picks(minSel = 0, minWeight = 4) shouldBe listOf(7, 8)
                picks(minSel = 0, minWeight = 7) shouldBe null
                // Total power 5: the minimum counts power, not cards.
                picks(minSel = 5, minWeight = Int.MIN_VALUE, maxSel = Int.MAX_VALUE) shouldBe listOf(7, 8, 9)
                picks(minSel = 1, minWeight = Int.MIN_VALUE, maxSel = Int.MAX_VALUE) shouldBe listOf(7)
            }
        }

        test("strategic distribution remains unmapped") {
            DefaultDecisions.forcedDistribution(distributionPrompt(total = 3, minPerTarget = 1, targets = listOf(300, 361))) shouldBe
                null
        }

        test("a division with no per-target minimum is left to the game") {
            val prompt = distributionPrompt(total = 2, minPerTarget = 0, targets = listOf(1, 300, 361))
            assertSoftly {
                DefaultDecisions.forcedDistribution(prompt) shouldBe null
                DefaultDecisions.distribution(prompt) shouldBe SimDecision.Distribution(emptyMap())
                // The same empty answer, supplied by a driver, maps to the same decision; a minimum-1 division still needs rows.
                SuppliedDecisionMapper.map(SuppliedDecision(intent = "distribute"), prompt) shouldBe
                    SuppliedMapping.Decision(SimDecision.Distribution(emptyMap()))
                SuppliedDecisionMapper
                    .map(
                        SuppliedDecision(intent = "distribute"),
                        distributionPrompt(total = 3, minPerTarget = 1, targets = listOf(300, 361)),
                    ).shouldBeInstanceOf<SuppliedMapping.Inexpressible>()
            }
        }

        test("modal default retains the option ctoId") {
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.CastingTimeOptionsReq_695e)
                    .setCastingTimeOptionsReq(
                        CastingTimeOptionsReq
                            .newBuilder()
                            .addCastingTimeOptionReq(
                                CastingTimeOptionReq
                                    .newBuilder()
                                    .setCtoId(3)
                                    .setCastingTimeOptionType(CastingTimeOptionType.Modal_a7b4)
                                    .setModalReq(
                                        ModalReq
                                            .newBuilder()
                                            .setMinSel(1)
                                            .setMaxSel(1)
                                            .addModalOptions(ModalOption.newBuilder().setGrpId(42_001))
                                            .addModalOptions(ModalOption.newBuilder().setGrpId(42_002)),
                                    ),
                            ),
                    ).build()

            DefaultDecisions.castingTimeOptions(prompt) shouldBe
                SimDecision.ModalChoice(ctoId = 3, selectedGrpIds = listOf(42_001))
        }

        fun modalPrompt(modal: ModalReq.Builder) =
            GREToClientMessage
                .newBuilder()
                .setType(GREMessageType.CastingTimeOptionsReq_695e)
                .setCastingTimeOptionsReq(
                    CastingTimeOptionsReq.newBuilder().addCastingTimeOptionReq(
                        CastingTimeOptionReq
                            .newBuilder()
                            .setCtoId(2)
                            .setCastingTimeOptionType(CastingTimeOptionType.Modal_a7b4)
                            .setModalReq(modal),
                    ),
                ).build()

        test("a repeatable mode choice repeats offered modes when fewer are offered than must be chosen") {
            val modal =
                ModalReq
                    .newBuilder()
                    .setMinSel(3)
                    .setMaxSel(3)
                    .setRepeatedSelectAllowed(true)
                    .addModalOptions(ModalOption.newBuilder().setGrpId(42_001))
                    .addModalOptions(ModalOption.newBuilder().setGrpId(42_003))
            DefaultDecisions.castingTimeOptions(modalPrompt(modal)) shouldBe
                SimDecision.ModalChoice(ctoId = 2, selectedGrpIds = listOf(42_001, 42_003, 42_001))
        }

        test("a weighted mode choice takes modes only while their weights fit the budget") {
            val modal =
                ModalReq
                    .newBuilder()
                    .setMinSel(3)
                    .setMaxSel(5)
                    .setRepeatedSelectAllowed(true)
                    .setIsWeighted(true)
                    .addModalOptions(ModalOption.newBuilder().setGrpId(42_001).setWeight(3))
                    .addModalOptions(ModalOption.newBuilder().setGrpId(42_002).setWeight(2))
            DefaultDecisions.castingTimeOptions(modalPrompt(modal)) shouldBe
                SimDecision.ModalChoice(ctoId = 2, selectedGrpIds = listOf(42_001, 42_002))
        }

        test("a required alternate additional cost picks an offered branch, not the decline ctoId") {
            val prompt =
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
                                    .setIsRequired(true)
                                    .setSelectNReq(
                                        SelectNReq
                                            .newBuilder()
                                            .setMinSel(1)
                                            .setMaxSel(1)
                                            .setIdType(IdType.PromptParameterIndex)
                                            .addIds(1)
                                            .addIds(2),
                                    ),
                            ),
                    ).build()

            DefaultDecisions.castingTimeOptions(prompt) shouldBe
                SimDecision.AlternateCost(ctoId = 2, optionIndex = 1)
        }

        test("distribution default preserves the full total when the remainder exceeds target count") {
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.DistributionReq_695e)
                    .setDistributionReq(
                        DistributionReq
                            .newBuilder()
                            .setMinAmount(7)
                            .setMaxAmount(7)
                            .setMinPerTarget(1)
                            .addTargetIds(10)
                            .addTargetIds(11),
                    ).build()

            val decision = DefaultDecisions.distribution(prompt).shouldBeInstanceOf<SimDecision.Distribution>()
            decision.amountsByInstanceId.values.sum() shouldBe 7
            decision.amountsByInstanceId shouldBe mapOf(10 to 6, 11 to 1)
        }

        test("grouped search default selects the first row up to maxSelect") {
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.SearchFromGroupsReq_695e)
                    .setSearchFromGroupsReq(
                        SearchFromGroupsReq.newBuilder().addGroups(
                            Group
                                .newBuilder()
                                .setGroupId(5004)
                                .setMaxSelect(1)
                                .addIds(105),
                        ),
                    ).build()
            DefaultDecisions.groupedSearch(prompt) shouldBe SimDecision.GroupedSearch(5004, listOf(105), 1)
        }

        test("unweighed group rows bottom the last hand cards, pile everything first, and leave scry alone") {
            val mulligan = londonMulligan((101..105).toList(), bottom = 2)
            val piles = piles(listOf(201, 202, 203))
            val scry = mulligan.toBuilder().apply { groupReqBuilder.context = GroupingContext.Scry_a0f6 }.build()

            assertSoftly {
                DefaultDecisions.groupRows(mulligan.groupReq)?.rows?.map { it.instanceIds } shouldBe
                    listOf(listOf(101, 102, 103), listOf(104, 105))
                DefaultDecisions.groupRows(piles.groupReq)?.rows?.map { it.instanceIds } shouldBe
                    listOf(listOf(201, 202, 203), emptyList())
                DefaultDecisions.groupRows(scry.groupReq) shouldBe null
            }
        }

        test("replacement default echoes the complete first row") {
            val row =
                ReplacementEffect
                    .newBuilder()
                    .setObjectInstance(7)
                    .setAffectedObject(7)
                    .setReplacementEffectId(9000)
                    .build()
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.SelectReplacementReq_695e)
                    .setSelectReplacementReq(
                        wotc.mtgo.gre.external.messaging.Messages.SelectReplacementReq
                            .newBuilder()
                            .addReplacements(row),
                    ).build()
            DefaultDecisions.selectReplacement(prompt) shouldBe SimDecision.SelectReplacement(row)
        }
    })

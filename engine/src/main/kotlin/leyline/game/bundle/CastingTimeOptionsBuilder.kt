package leyline.game.bundle

import leyline.bridge.handoff.DeferredCastCostPlan
import leyline.bridge.handoff.ManaRequirementSpec
import leyline.config.CostChoicePresentation
import leyline.config.EngineSettings
import leyline.game.mapping.PromptIds
import wotc.mtgo.gre.external.messaging.Messages.*

/** Pure proto builders for CastingTimeOptionsReq prompt variants. */
object CastingTimeOptionsBuilder {
    /** A modal option's emitted grpId and its `+ {cost}`; empty cost means free. */
    data class ModalOptionSpec(
        val grpId: Int,
        val cost: List<Pair<ManaColor, Int>> = emptyList(),
        val weight: Int = 0,
    )

    /**
     * Build a [ModalReq] + [CastingTimeOptionsReq] proto for a modal prompt.
     *
     * Per-mode `modeCost` and `excludedOptions` are populated when supplied.
     *
     * @param parentGrpId the abilityGrpId of the modal ability
     * @param modalOptions pickable modal options in render order
     * @param excludedOptions modes that exist on the card but aren't pickable now
     * @param sourceInstanceId the instanceId for affectedId/affectorId
     * @param grpId the grpId for the CTO entry (card grpId for spells, ability grpId for triggers)
     * @param ctoId CTO identifier (1-2 for spell-time, 3 for triggered abilities)
     * @param playerIdToPrompt seat number to prompt (null omits the field)
     */
    @Suppress("LongParameterList") // Each param maps to one explicit proto field; bundling into a struct just renames the bag.
    fun buildModalCastingTimeOptionsReq(
        parentGrpId: Int,
        modalOptions: List<ModalOptionSpec>,
        minSel: Int,
        maxSel: Int,
        sourceInstanceId: Int,
        grpId: Int,
        ctoId: Int = 2,
        playerIdToPrompt: Int? = null,
        excludedOptions: List<ModalOptionSpec> = emptyList(),
        allowRepeat: Boolean = false,
        weighted: Boolean = false,
    ): CastingTimeOptionsReq {
        val modalReq =
            ModalReq
                .newBuilder()
                .setAbilityGrpId(parentGrpId)
                .setMinSel(minSel)
                .setMaxSel(maxSel)
                .setRepeatedSelectAllowed(allowRepeat)
                .setIsWeighted(weighted)
        var modeCostId = 1
        for (option in modalOptions) {
            val opt = ModalOption.newBuilder().setGrpId(option.grpId).setWeight(option.weight)
            option.cost.forEach { (color, count) ->
                opt.addModeCost(buildManaCost(color, count, modeCostId++))
            }
            modalReq.addModalOptions(opt)
        }
        for (option in excludedOptions) {
            val opt = ModalOption.newBuilder().setGrpId(option.grpId).setWeight(option.weight)
            option.cost.forEach { (color, count) ->
                opt.addModeCost(buildManaCost(color, count, modeCostId++))
            }
            modalReq.addExcludedOptions(opt)
        }
        val ctoBuilder =
            CastingTimeOptionReq
                .newBuilder()
                .setCtoId(ctoId)
                .setCastingTimeOptionType(CastingTimeOptionType.Modal_a7b4)
                .setAffectedId(sourceInstanceId)
                .setAffectorId(sourceInstanceId)
                .setGrpId(grpId)
                .setIsRequired(true)
                .setModalReq(modalReq)
        if (playerIdToPrompt != null) {
            ctoBuilder.setPlayerIdToPrompt(playerIdToPrompt)
        }
        return CastingTimeOptionsReq
            .newBuilder()
            .addCastingTimeOptionReq(ctoBuilder)
            .build()
    }

    /** Build a single-color [Cost] message for a `+ {cost}` mode entry. */
    private fun buildManaCost(
        color: ManaColor,
        count: Int,
        id: Int,
    ): Cost =
        Cost
            .newBuilder()
            .setId(id)
            .setType(CostType.Mana)
            .setManaCost(
                ManaCost
                    .newBuilder()
                    .addColor(color)
                    .setCount(count),
            ).build()

    /** Build optional-cost options with the label policy the host selected in [settings]. */
    internal fun buildOptionalCostCastingTimeOptionsReq(
        instanceId: Int,
        optionalCosts: List<DeferredCastCostPlan.OptionalCostEntry>,
        playerIdToPrompt: Int,
        baseManaCost: List<Pair<ManaColor, Int>>,
        settings: EngineSettings,
    ): CastingTimeOptionsReq =
        buildOptionalCostCastingTimeOptionsReq(
            instanceId = instanceId,
            optionalCosts = optionalCosts,
            playerIdToPrompt = playerIdToPrompt,
            baseManaCost = baseManaCost,
            presentation = settings.costChoicePresentation,
        )

    /**
     * Build a [CastingTimeOptionsReq] for optional costs.
     *
     * `playerIdToPrompt` and `baseManaCost` (with `objectId = instanceId`) are
     * populated on every entry including Done; some renderers require both.
     */
    internal fun buildOptionalCostCastingTimeOptionsReq(
        instanceId: Int,
        optionalCosts: List<DeferredCastCostPlan.OptionalCostEntry>,
        playerIdToPrompt: Int,
        baseManaCost: List<Pair<ManaColor, Int>>,
        presentation: CostChoicePresentation = CostChoicePresentation.Native,
    ): CastingTimeOptionsReq {
        val manaRequirements =
            baseManaCost.map { (color, count) ->
                ManaRequirement
                    .newBuilder()
                    .addColor(color)
                    .setCount(count)
                    .setObjectId(instanceId)
                    .build()
            }
        val ctoReqBuilder = CastingTimeOptionsReq.newBuilder()
        val comparison =
            optionalCosts.singleOrNull()?.effectComparison.takeIf { presentation == CostChoicePresentation.ForgeText }
        for ((i, cost) in optionalCosts.withIndex()) {
            val ctoId = i + 1
            ctoReqBuilder.addCastingTimeOptionReq(
                CastingTimeOptionReq
                    .newBuilder()
                    .setCtoId(ctoId)
                    .setCastingTimeOptionType(cost.type)
                    .setAffectedId(instanceId)
                    .setAffectorId(instanceId)
                    .setGrpId(cost.abilityGrpId)
                    .setPlayerIdToPrompt(playerIdToPrompt)
                    .addAllManaCost(manaRequirements)
                    .apply {
                        if (presentation == CostChoicePresentation.ForgeText) {
                            val row = Prompt.newBuilder()
                            cost.description?.takeIf { it.isNotBlank() }?.let { text ->
                                row.addParameters(
                                    PromptParameter
                                        .newBuilder()
                                        .setParameterName("Cost")
                                        .setType(ParameterType.NonLocalizedString)
                                        .setStringValue(text),
                                )
                            }
                            comparison?.let { row.addParameters(castEffectParameter(instanceId, it.paidDamage, it.paidScry)) }
                            if (row.parametersCount > 0) setPrompt(row)
                        }
                    },
            )
        }
        ctoReqBuilder.addCastingTimeOptionReq(
            CastingTimeOptionReq
                .newBuilder()
                .setCtoId(0)
                .setCastingTimeOptionType(CastingTimeOptionType.Done)
                .setIsRequired(true)
                .setPlayerIdToPrompt(playerIdToPrompt)
                .addAllManaCost(manaRequirements)
                .apply {
                    comparison?.let {
                        setPrompt(Prompt.newBuilder().addParameters(castEffectParameter(instanceId, it.plainDamage, 0)))
                    }
                },
        )
        return ctoReqBuilder.build()
    }

    private fun castEffectParameter(
        sourceId: Int,
        damage: Int,
        scry: Int,
    ): PromptParameter.Builder =
        PromptParameter
            .newBuilder()
            .setParameterName("CastEffectV1")
            .setType(ParameterType.NonLocalizedString)
            .setStringValue("$sourceId:$damage:$scry")

    fun buildManaTypeCastingTimeOptionsReq(
        instanceId: Int,
        grpId: Int,
        playerIdToPrompt: Int,
        rows: List<List<ManaColor>>,
        manaCost: List<ManaRequirementSpec>,
    ): CastingTimeOptionsReq {
        val manaRequirements = manaCost.map { it.toProto(instanceId) }
        val ctoReqBuilder = CastingTimeOptionsReq.newBuilder()
        for ((index, colors) in rows.withIndex()) {
            val ctoId = index + 2
            ctoReqBuilder.addCastingTimeOptionReq(
                CastingTimeOptionReq
                    .newBuilder()
                    .setCtoId(ctoId)
                    .setCastingTimeOptionType(CastingTimeOptionType.ManaType)
                    .setAffectedId(instanceId)
                    .setAffectorId(instanceId)
                    .setGrpId(grpId)
                    .setPlayerIdToPrompt(playerIdToPrompt)
                    .setIsRequired(true)
                    .setSelectManaTypeReq(
                        SelectManaTypeReq
                            .newBuilder()
                            .addAllManaColors(colors)
                            .setSourceId(instanceId),
                    ).addAllManaCost(manaRequirements),
            )
        }
        return ctoReqBuilder.build()
    }

    private fun ManaRequirementSpec.toProto(objectId: Int): ManaRequirement =
        ManaRequirement
            .newBuilder()
            .addAllColor(colors)
            .setCount(count)
            .setObjectId(objectId)
            .build()

    /** Build alternate-cost options with the label policy the host selected in [settings]. */
    internal fun buildChooseOrCostCastingTimeOptionsReq(
        instanceId: Int,
        grpId: Int,
        playerIdToPrompt: Int,
        choices: List<DeferredCastCostPlan.AlternateCostChoice>,
        settings: EngineSettings,
    ): CastingTimeOptionsReq =
        buildChooseOrCostCastingTimeOptionsReq(
            instanceId = instanceId,
            grpId = grpId,
            playerIdToPrompt = playerIdToPrompt,
            choices = choices,
            presentation = settings.costChoicePresentation,
        )

    /** Resolve labels from frozen choices before the coordinator commits the request. */
    internal fun buildChooseOrCostCastingTimeOptionsReq(
        instanceId: Int,
        grpId: Int,
        playerIdToPrompt: Int,
        choices: List<DeferredCastCostPlan.AlternateCostChoice>,
        presentation: CostChoicePresentation,
    ): CastingTimeOptionsReq {
        val optionCount = choices.size
        val labels =
            when (presentation) {
                CostChoicePresentation.Native -> {
                    val ids = choices.map { nativeAdditionalCostPromptId(it.kind) }
                    if (ids.all { it != null }) {
                        ids.filterNotNull().map { id ->
                            PromptParameter
                                .newBuilder()
                                .setParameterName("Cost")
                                .setType(ParameterType.PromptId)
                                .setPromptId(id)
                                .build()
                        }
                    } else {
                        emptyList()
                    }
                }
                CostChoicePresentation.ForgeText ->
                    choices.map { choice ->
                        PromptParameter
                            .newBuilder()
                            .setParameterName("Cost")
                            .setType(ParameterType.NonLocalizedString)
                            .setStringValue(choice.description)
                            .build()
                    }
            }
        val ctoId = 2
        val selectPrompt =
            Prompt
                .newBuilder()
                .setPromptId(if (labels.isNotEmpty()) PromptIds.CHOOSE_OR_COST else PromptIds.SELECT_N)
                .addAllParameters(labels)
                .build()
        val selectNReq =
            SelectNReq
                .newBuilder()
                .setMinSel(1)
                .setMaxSel(1)
                .setListType(SelectionListType.Dynamic)
                .setIdType(IdType.PromptParameterIndex)
                .setValidationType(SelectionValidationType.NonRepeatable)
                .setSourceId(instanceId)
                .setPrompt(selectPrompt)
                .apply {
                    repeat(optionCount) { index -> addIds(index + 1) }
                }.build()

        return CastingTimeOptionsReq
            .newBuilder()
            .addCastingTimeOptionReq(
                CastingTimeOptionReq
                    .newBuilder()
                    .setCtoId(ctoId)
                    .setCastingTimeOptionType(CastingTimeOptionType.ChooseOrCost)
                    .setAffectedId(instanceId)
                    .setAffectorId(instanceId)
                    .setGrpId(grpId)
                    .setPlayerIdToPrompt(playerIdToPrompt)
                    .setIsRequired(true)
                    .setSelectNReq(selectNReq),
            ).build()
    }

    private fun nativeAdditionalCostPromptId(kind: DeferredCastCostPlan.AdditionalCostKind): Int? =
        when (kind) {
            DeferredCastCostPlan.AdditionalCostKind.Mana -> PromptIds.CHOOSE_OR_COST_PAY_MANA
            DeferredCastCostPlan.AdditionalCostKind.Blight -> PromptIds.CHOOSE_OR_COST_PAY_BLIGHT
            DeferredCastCostPlan.AdditionalCostKind.Sacrifice -> PromptIds.CHOOSE_OR_COST_PAY_SACRIFICE
            DeferredCastCostPlan.AdditionalCostKind.SacrificeArtifact -> PromptIds.CHOOSE_OR_COST_PAY_SACRIFICE_ARTIFACT
            DeferredCastCostPlan.AdditionalCostKind.DiscardCard -> PromptIds.CHOOSE_OR_COST_PAY_DISCARD
            DeferredCastCostPlan.AdditionalCostKind.Exile -> PromptIds.CHOOSE_OR_COST_PAY_EXILE_FROM_GRAVE
            is DeferredCastCostPlan.AdditionalCostKind.PayLife ->
                PromptIds.CHOOSE_OR_COST_PAY_THREE_LIFE.takeIf { kind.amount == 3 }
            DeferredCastCostPlan.AdditionalCostKind.Unsupported -> null
        }
}

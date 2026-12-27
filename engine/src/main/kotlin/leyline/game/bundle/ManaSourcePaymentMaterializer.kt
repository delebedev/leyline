package leyline.game.bundle

import leyline.bridge.handoff.ManaSourcePaymentKind
import leyline.bridge.handoff.ManaSourcePaymentWindowValue
import leyline.bridge.types.ProjectionKey
import leyline.bridge.types.StackAbilityKey
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.PromptIds
import leyline.game.state.ProjectionState
import leyline.game.state.ProjectionTransition
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AutoTapAction
import wotc.mtgo.gre.external.messaging.Messages.AutoTapActionsAvailableReq
import wotc.mtgo.gre.external.messaging.Messages.AutoTapSolution
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.IdType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ManaInfo
import wotc.mtgo.gre.external.messaging.Messages.ManaPaymentOption
import wotc.mtgo.gre.external.messaging.Messages.ManaRequirement
import wotc.mtgo.gre.external.messaging.Messages.ManaSpecType
import wotc.mtgo.gre.external.messaging.Messages.OptionContext
import wotc.mtgo.gre.external.messaging.Messages.ParameterType
import wotc.mtgo.gre.external.messaging.Messages.PayCostsReq
import wotc.mtgo.gre.external.messaging.Messages.Prompt
import wotc.mtgo.gre.external.messaging.Messages.PromptParameter
import wotc.mtgo.gre.external.messaging.Messages.SelectNReq
import wotc.mtgo.gre.external.messaging.Messages.SelectionContext
import wotc.mtgo.gre.external.messaging.Messages.SelectionListType
import wotc.mtgo.gre.external.messaging.Messages.SelectionValidationType

/** Value-only GRE preparation for coordinator-owned iterative mana-source payments. */
internal class ManaSourcePaymentMaterializer(
    private val seatId: Int,
) {
    data class Prepared(
        val bundle: BundleBuilder.BundleResult,
        val transition: ProjectionTransition,
        val closesPlaybackFrame: Boolean,
    )

    fun prepare(
        gameState: GameStateMessage,
        gameStateId: Int,
        counter: LogicalSequencePlanner,
        projection: ProjectionState,
        transition: ProjectionTransition,
        window: ManaSourcePaymentWindowValue,
    ): Prepared {
        val request = payCostsRequest(window, projection)
        val messages =
            listOf(
                makeGRE(GREMessageType.GameStateMessage_695e, gameStateId, counter.nextMsgId()) {
                    it.gameStateMessage = gameState
                },
                makeGRE(GREMessageType.PayCostsReq_695e, gameStateId, counter.nextMsgId()) {
                    it.payCostsReq = request
                    it.prompt = paymentPrompt(window)
                    // Declining an optional payment goes on with the resolution; cancelling any other abandons the spell.
                    it.allowCancel =
                        if (window.kind == ManaSourcePaymentKind.OptionalPayment) AllowCancel.Continue else AllowCancel.Abort
                    it.allowUndo = true
                },
            )
        return Prepared(
            BundleBuilder.BundleResult(messages, actionGameStateId = gameStateId),
            transition,
            closesPlaybackFrame = true,
        )
    }

    private fun payCostsRequest(
        window: ManaSourcePaymentWindowValue,
        projection: ProjectionState,
    ): PayCostsReq {
        val attackTax = window.kind == ManaSourcePaymentKind.AttackTax
        val sourceInstanceId =
            if (attackTax) {
                seatId
            } else {
                window.stackAbilityForgeId?.let { projection.requireInstanceId(StackAbilityKey.FromAbility(it)) }
                    ?: window.sourceForgeCardId?.let { projection.requireInstanceId(it) }
                    ?: 0
            }
        val manaCost = window.manaCost.ifEmpty { if (attackTax) listOf(emptyList<ManaColor>() to 0) else emptyList() }
        val actions = paymentActions(window, projection)
        return PayCostsReq
            .newBuilder()
            .addAllManaCost(
                manaCost.map { (colors, count) ->
                    ManaRequirement
                        .newBuilder()
                        .addAllColor(colors)
                        .setCount(count)
                        .setObjectId(sourceInstanceId)
                        .apply {
                            if ((attackTax || window.kind == ManaSourcePaymentKind.Waterbend) && window.sourceAbilityGrpId != 0) {
                                abilityGrpId = window.sourceAbilityGrpId
                            }
                        }.build()
                },
            ).setPaymentActions(actions)
            .apply {
                window.autoTapSolution?.let { offeredPlan(it, actions, window.manaCost) }?.let {
                    setAutoTapActionsReq(AutoTapActionsAvailableReq.newBuilder().addAutoTapSolutions(it))
                }
            }.setPaymentSelection(
                SelectNReq
                    .newBuilder()
                    .setContext(SelectionContext.ManaPool)
                    .setOptionContext(OptionContext.Payment)
                    .setListType(SelectionListType.Dynamic)
                    .setIdType(IdType.ManaId)
                    .setValidationType(SelectionValidationType.NonRepeatable)
                    .setMinWeight(Int.MIN_VALUE)
                    .setMaxWeight(Int.MAX_VALUE),
            ).build()
    }

    /**
     * The offered actions, each predictive mana numbered with a `manaId` of its own across the request: a plan
     * step names its mana by the id of the offered option it takes.
     */
    private fun paymentActions(
        window: ManaSourcePaymentWindowValue,
        projection: ProjectionState,
    ): ActionsAvailableReq =
        ActionsAvailableReq
            .newBuilder()
            .apply {
                window.manaAbilities.forEach { addActions(it.action) }
                window.candidates.forEach { candidate ->
                    val instanceId = projection.requireInstanceId(candidate.forgeCardId)
                    val mana =
                        ManaInfo
                            .newBuilder()
                            .setColor(candidate.paymentColor)
                            .setSrcInstanceId(instanceId)
                            .addSpecs(ManaInfo.Spec.newBuilder().setType(ManaSpecType.Predictive))
                            .apply {
                                if (candidate.fromCreature || window.kind == ManaSourcePaymentKind.Convoke) {
                                    addSpecs(ManaInfo.Spec.newBuilder().setType(ManaSpecType.FromCreature))
                                }
                            }.addSpecs(ManaInfo.Spec.newBuilder().setType(ManaSpecType.ManaSubstitution))
                            .setAbilityGrpId(window.kind.paymentAbilityGrpId())
                            .setCount(1)
                            .build()
                    addActions(
                        Action
                            .newBuilder()
                            .setActionType(ActionType.MakePayment)
                            .setGrpId(candidate.grpId)
                            .setInstanceId(instanceId)
                            .setFacetId(instanceId)
                            .setAbilityGrpId(window.kind.paymentAbilityGrpId())
                            .addManaPaymentOptions(ManaPaymentOption.newBuilder().addMana(mana)),
                    )
                }
                var manaId = MANA_SOURCE_MANA_ID_BASE
                actionsBuilderList.forEach { action ->
                    action.manaPaymentOptionsBuilderList.forEach { option ->
                        option.manaBuilderList.forEach { it.manaId = manaId++ }
                    }
                }
            }.build()

    /**
     * Forge's [plan] in the terms of the offered [actions]: the client applies a plan only when each step is one
     * of them and carries that action's payment option, `manaId` included. A step that taps a payment candidate
     * for its mana names the candidate's `Make_Payment` instead, as the candidate is offered only that way; Forge
     * still pays the rest with its own plan. A plan with a step nothing offers (a source whose cost the payment
     * cannot ask about, a card already chosen), a mana step on an action with no option, or a candidate step whose
     * payment does not pay what the step made is no plan.
     */
    private fun offeredPlan(
        plan: AutoTapSolution,
        actions: ActionsAvailableReq,
        manaCost: List<Pair<List<ManaColor>, Int>>,
    ): AutoTapSolution? {
        val candidates = actions.actionsList.filter { it.actionType == ActionType.MakePayment }.associateBy { it.instanceId }
        val manaActions =
            actions.actionsList
                .filter { it.actionType == ActionType.ActivateMana }
                .associateBy { it.instanceId to it.abilityGrpId }
        val steps =
            plan.autoTapActionsList.map { step ->
                val candidate = candidates[step.instanceId]
                if (candidate == null) {
                    val action = manaActions[step.instanceId to step.abilityGrpId] ?: return null
                    // Forge's predicted mana can add trigger mana the offered option leaves out: fall back to an option
                    // sharing a colour, then to the first.
                    val made = step.manaPaymentOption.made()
                    val options = action.manaPaymentOptionsList
                    val option =
                        options.firstOrNull { it.made() == made }
                            ?: options.firstOrNull { it.made().keys.any(made::containsKey) }
                            ?: options.firstOrNull()
                            ?: return null
                    return@map step.toBuilder().setManaPaymentOption(option).build()
                }
                if (!paysAsStep(candidate, step, manaCost)) return null
                // A plan step's mana carries no FromCreature spec.
                val option =
                    candidate.manaPaymentOptionsList.single().toBuilder().apply {
                        manaBuilderList.forEach { mana ->
                            val specs = mana.specsList.filter { it.type != ManaSpecType.FromCreature }
                            mana.clearSpecs().addAllSpecs(specs)
                        }
                    }
                step
                    .toBuilder()
                    .setAbilityGrpId(candidate.abilityGrpId)
                    .setManaPaymentOption(option)
                    .build()
            }
        return plan
            .toBuilder()
            .clearAutoTapActions()
            .addAllAutoTapActions(steps)
            .build()
    }

    /**
     * Whether [candidate]'s one payment pays what Forge's [step] made: one mana, of the colour the candidate pays,
     * or, for a candidate that pays generic, of a colour no coloured symbol of [manaCost] asks for.
     */
    private fun paysAsStep(
        candidate: Action,
        step: AutoTapAction,
        manaCost: List<Pair<List<ManaColor>, Int>>,
    ): Boolean {
        val made = step.manaPaymentOption.manaList
        if (made.sumOf { it.count } != 1) return false
        val color = made.single { it.count == 1 }.color
        val pays =
            candidate.manaPaymentOptionsList
                .single()
                .manaList
                .single()
                .color
        return if (pays == ManaColor.Colorless_afc9) {
            manaCost.none { (colors, _) -> colors != listOf(ManaColor.Generic) && color in colors }
        } else {
            color == pays
        }
    }

    private fun ManaPaymentOption.made(): Map<ManaColor, Int> = manaList.groupingBy { it.color }.fold(0) { sum, mana -> sum + mana.count }

    private fun paymentPrompt(window: ManaSourcePaymentWindowValue): Prompt =
        Prompt
            .newBuilder()
            .setPromptId(PromptIds.PAY_COSTS)
            .apply {
                window.costString?.let { cost ->
                    addParameters(
                        PromptParameter
                            .newBuilder()
                            .setParameterName("Cost")
                            .setType(ParameterType.NonLocalizedString)
                            .setStringValue(cost),
                    )
                }
            }.build()

    private fun ManaSourcePaymentKind.paymentAbilityGrpId(): Int =
        when (this) {
            ManaSourcePaymentKind.Convoke -> KeywordAbilityIds.CONVOKE_PAYMENT
            ManaSourcePaymentKind.Improvise -> KeywordAbilityIds.IMPROVISE
            ManaSourcePaymentKind.Waterbend -> WATERBEND_PAYMENT_ABILITY_GRP_ID
            ManaSourcePaymentKind.OptionalPayment -> 0
            ManaSourcePaymentKind.AttackTax -> 0
        }

    private fun ProjectionState.requireInstanceId(key: ProjectionKey): Int =
        identities.keyToInstanceId[key]?.value ?: error("Mana payment object $key has no projected instance id")

    private fun makeGRE(
        type: GREMessageType,
        gameStateId: Int,
        msgId: Int,
        configure: (GREToClientMessage.Builder) -> Unit,
    ): GREToClientMessage =
        GREToClientMessage
            .newBuilder()
            .setType(type)
            .setMsgId(msgId)
            .setGameStateId(gameStateId)
            .addSystemSeatIds(seatId)
            .also(configure)
            .build()

    private companion object {
        const val MANA_SOURCE_MANA_ID_BASE = 50_000
        const val WATERBEND_PAYMENT_ABILITY_GRP_ID = 384
    }
}

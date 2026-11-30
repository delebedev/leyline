package leyline.copilot

import forge.game.card.Card
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.game.state.GameBridge
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/**
 * Turns the pending prompt a seat is facing into a [CopilotProposal] — the
 * Forge-AI decision brain's answer, expressed as an autoplay intent a client
 * driver can realise. Read-only: consulting the AI never submits on the seat's
 * behalf, so a live match can be observed without displacing the client.
 *
 * Every consult is wrapped so a missing game, an unmapped decision, or a Forge
 * internal throwing degrades to an `unrealizable` proposal instead of an error
 * — the loop consumes those as gesture-layer gaps rather than crashing.
 */
class CopilotProposalService(
    private val bridge: GameBridge,
    private val seatId: SeatId,
) {
    // A MatchSession shares one service with every advice caller because Forge
    // AI consultations temporarily occupy one fixed controller slot.
    private val consultationLock = Any()
    private val policy = ForgeAiPolicy({ bridge }, seatId)
    private val advisor = PromptDecisionAdvisor(policy)
    private val resolver = EntityResolver(::resolveEntity)

    /** Forge-AI heuristic position score for the seat; null when eval fails. */
    fun evaluate(): EvalScore? = policy.evaluateGameState()?.let { EvalScore(it.value, it.availableValue) }

    /** Complete Copilot-host decision before native realization. */
    internal fun decide(prompt: GREToClientMessage): PromptDecisionResult {
        val result = advisor.decide(prompt)
        if (result is PromptDecisionResult.Chosen || prompt.type != GREMessageType.ActionsAvailableReq_695e) return result
        val proactive = policy.chooseMain2ProactivePermanent(prompt.actionsAvailableReq.actionsList) ?: return result
        return PromptDecisionResult.Chosen(
            decision = SimDecision.PerformAction(proactive.action),
            source = PromptDecisionSource.CopilotSafeguard,
            forgeAiAttempted = result.forgeAiAttempted,
        )
    }

    /** Propose a response for [prompt]; null / uncovered / failed consults yield `unrealizable`. */
    fun propose(prompt: GREToClientMessage?): CopilotProposal =
        synchronized(consultationLock) {
            if (prompt == null) {
                return@synchronized CopilotProposalRealizer.unrealizable(
                    GREMessageType.PromptReq,
                    seatId.value,
                    "no pending prompt for seat ${seatId.value}",
                )
            }
            val proposal =
                runCatching { route(prompt) }
                    .getOrElse { t ->
                        log.warn("copilot proposal for {} failed: {}", prompt.type, t.message, t)
                        CopilotProposalRealizer.unrealizable(prompt.type, seatId.value, "consult failed: ${t.message}")
                    }
            stampPrompt(proposal, prompt)
        }

    /**
     * Realize a caller-supplied decision for [prompt] through the same
     * per-prompt steps [propose] uses for the Forge-AI decision. A decision
     * the supplied vocabulary cannot express yields `unrealizable` with the
     * missing piece as its reason. Nothing is submitted.
     */
    fun realize(
        prompt: GREToClientMessage?,
        supplied: SuppliedDecision,
    ): CopilotProposal =
        synchronized(consultationLock) {
            if (prompt == null) {
                return@synchronized CopilotProposalRealizer.unrealizable(
                    GREMessageType.PromptReq,
                    seatId.value,
                    "no pending prompt for seat ${seatId.value}",
                )
            }
            val proposal =
                runCatching {
                    when (val mapping = SuppliedDecisionMapper.map(supplied, prompt)) {
                        is SuppliedMapping.Decision -> stepFor(mapping.decision, prompt, SUPPLIED_PLAN)
                        SuppliedMapping.StartingPlayer -> startingPlayerProposal(prompt)
                        is SuppliedMapping.Inexpressible -> CopilotProposalRealizer.unrealizable(prompt.type, seatId.value, mapping.reason)
                    }
                }.getOrElse { t ->
                    log.warn("supplied decision for {} failed: {}", prompt.type, t.message, t)
                    CopilotProposalRealizer.unrealizable(prompt.type, seatId.value, "realize failed: ${t.message}")
                }
            stampPrompt(proposal, prompt)
        }

    /** Next deliverable step toward [decision] on [prompt]; iterative declarations diff against committed picks. */
    private fun stepFor(
        decision: SimDecision,
        prompt: GREToClientMessage,
        plan: String,
    ): CopilotProposal =
        when {
            decision is SimDecision.SelectTargets && prompt.type == GREMessageType.SelectTargetsReq_695e ->
                targetStep(prompt, decision, plan)
            decision is SimDecision.DeclareAttackers && prompt.type == GREMessageType.DeclareAttackersReq_695e ->
                attackerStep(prompt, decision)
            decision is SimDecision.DeclareBlockers && prompt.type == GREMessageType.DeclareBlockersReq_695e ->
                blockerStep(prompt, decision)
            else -> proposalFor(decision, prompt)
        }

    // The advisor owns ordinary prompt support; only Copilot host strategy and
    // incremental delivery differ here.
    @Suppress("ElseCaseInsteadOfExhaustiveWhen")
    private fun route(prompt: GREToClientMessage): CopilotProposal =
        when (prompt.type) {
            GREMessageType.ChooseStartingPlayerReq_695e -> startingPlayerProposal(prompt)

            GREMessageType.ActionsAvailableReq_695e -> aarProposal(prompt)

            // Two-round-trip targeting: diff the prompt's committed picks
            // against the AI's desired set — select the missing, Submit (stamped
            // with this prompt's msgId) once they match. On the fully-committed
            // re-prompt the AI can no longer re-pick (targets echo as Unselect),
            // so an already-satisfied committed set stands as the desired set.
            GREMessageType.SelectTargetsReq_695e -> targetProposal(prompt)

            // Copilot supplies an allocation even when the prompt leaves a strategic choice.
            GREMessageType.DistributionReq_695e -> proposalFor(DefaultDecisions.distribution(prompt), prompt)

            // Two-round-trip declaration: diff the prompt's committed set
            // against the AI's desired set — one toggle per consult, Submit
            // (stamped with this prompt's msgId) once they match.
            GREMessageType.DeclareAttackersReq_695e -> attackersProposal(prompt)

            // Send the complete blocker plan once. A re-prompt carrying any
            // committed assignment is the accepted echo and submits without
            // consulting the AI against its own intermediate declaration.
            GREMessageType.DeclareBlockersReq_695e -> blockersProposal(prompt)

            else -> advisedProposal(prompt)
        }

    private fun advisedProposal(prompt: GREToClientMessage): CopilotProposal =
        when (val result = advisor.decide(prompt)) {
            is PromptDecisionResult.Chosen -> proposalFor(result.decision, prompt)
            is PromptDecisionResult.Unavailable -> unavailableProposal(prompt, result)
        }

    private fun startingPlayerProposal(prompt: GREToClientMessage): CopilotProposal =
        CopilotProposalRealizer.chooseStartingPlayer(
            promptType = prompt.type,
            seat = seatId.value,
            gsId = prompt.gameStateId,
            respId = prompt.msgId,
        )

    private fun aarProposal(prompt: GREToClientMessage): CopilotProposal {
        val result = decide(prompt)
        if (result is PromptDecisionResult.Chosen) return proposalFor(result.decision, prompt)
        return unavailableProposal(prompt, result as PromptDecisionResult.Unavailable)
    }

    private fun targetProposal(prompt: GREToClientMessage): CopilotProposal {
        val result = advisor.decide(prompt)
        if (result is PromptDecisionResult.Unavailable) return unavailableProposal(prompt, result)
        val desired =
            (result as PromptDecisionResult.Chosen).decision as? SimDecision.SelectTargets
                ?: return CopilotProposalRealizer.unrealizable(prompt.type, seatId.value, "advisor returned a non-target decision")
        return targetStep(prompt, desired, ADVISOR_PLAN)
    }

    private fun targetStep(
        prompt: GREToClientMessage,
        desired: SimDecision.SelectTargets,
        plan: String,
    ): CopilotProposal {
        val req = prompt.selectTargetsReq
        val committed = TargetSelectionDiff.committedTargets(req)
        val step =
            TargetSelectionDiff.step(req = req, committed = committed, desired = desired.targetGroups)
                ?: return CopilotProposalRealizer.unrealizable(
                    prompt.type,
                    seatId.value,
                    "$plan target plan cannot converge from committed groups",
                )
        return proposalFor(step, prompt)
    }

    private fun attackersProposal(prompt: GREToClientMessage): CopilotProposal {
        val result = advisor.decide(prompt)
        if (result is PromptDecisionResult.Unavailable) return unavailableProposal(prompt, result)
        val decision =
            (result as PromptDecisionResult.Chosen).decision as? SimDecision.DeclareAttackers
                ?: return CopilotProposalRealizer.unrealizable(prompt.type, seatId.value, "advisor returned a non-attacker decision")
        return attackerStep(prompt, decision)
    }

    private fun attackerStep(
        prompt: GREToClientMessage,
        decision: SimDecision.DeclareAttackers,
    ): CopilotProposal {
        val req = prompt.declareAttackersReq
        val step =
            CombatDeclarationDiff.attackerStep(
                committed = CombatDeclarationDiff.committedAttackers(req),
                desired = CombatDeclarationDiff.qualifiedDesiredAttackers(req, decision.attackerInstanceIds.toSet()),
            )
        return proposalFor(step, prompt)
    }

    private fun blockersProposal(prompt: GREToClientMessage): CopilotProposal {
        val result = advisor.decide(prompt)
        if (result is PromptDecisionResult.Unavailable) return unavailableProposal(prompt, result)
        val decision = (result as PromptDecisionResult.Chosen).decision
        if (decision == SimDecision.DeclareNoBlockers) return proposalFor(decision, prompt)
        val blockers =
            decision as? SimDecision.DeclareBlockers
                ?: return CopilotProposalRealizer.unrealizable(prompt.type, seatId.value, "advisor returned a non-blocker decision")
        return blockerStep(prompt, blockers)
    }

    private fun blockerStep(
        prompt: GREToClientMessage,
        blockers: SimDecision.DeclareBlockers,
    ): CopilotProposal {
        val req = prompt.declareBlockersReq
        val step =
            CombatDeclarationDiff.blockerStep(
                committed = CombatDeclarationDiff.committedBlocks(req),
                desired = CombatDeclarationDiff.qualifiedDesiredBlocks(req, blockers.assignments),
            )
        return proposalFor(step, prompt)
    }

    private fun unavailableProposal(
        prompt: GREToClientMessage,
        result: PromptDecisionResult.Unavailable,
    ): CopilotProposal {
        val fallback =
            when {
                result.reason !in setOf(PromptUnavailableReason.NoForgeChoice, PromptUnavailableReason.RejectedAttempt) -> null
                prompt.type == GREMessageType.ActionsAvailableReq_695e -> SimDecision.PassPriority
                prompt.type == GREMessageType.PayCostsReq_695e &&
                    prompt.payCostsReq.autoTapActionsReq.autoTapSolutionsCount == 0 -> SimDecision.CancelAction
                else -> null
            }
        return fallback?.let { proposalFor(it, prompt) }
            ?: CopilotProposalRealizer.unrealizable(
                prompt.type,
                seatId.value,
                if (result.reason == PromptUnavailableReason.UnsupportedPrompt) {
                    "prompt type ${prompt.type} has no copilot decoder"
                } else {
                    "advisor unavailable: ${result.reason.name}: ${result.detail}"
                },
            )
    }

    /** Realize the decision and attach its ordered delivery messages. */
    private fun proposalFor(
        decision: SimDecision,
        prompt: GREToClientMessage,
    ): CopilotProposal =
        CopilotProposalRealizer.realize(
            decision = decision,
            promptType = prompt.type,
            seat = seatId.value,
            resolve = resolver,
            gsId = prompt.gameStateId,
            respId = prompt.msgId,
        )

    private fun stampPrompt(
        proposal: CopilotProposal,
        prompt: GREToClientMessage,
    ): CopilotProposal =
        proposal.copy(
            promptKey = "${prompt.gameStateId}:${prompt.msgId}",
            gameStateId = prompt.gameStateId,
            respId = prompt.msgId,
        )

    private fun resolveEntity(instanceId: Int): EntityRef {
        val card =
            bridge.getForgeCardId(InstanceId(instanceId))?.let { bridge.findCard(it) }
                ?: return EntityRef(instanceId = instanceId, kind = "player")
        return EntityRef(
            instanceId = instanceId,
            kind = "card",
            name = card.name,
            grpId = bridge.cardRepository.findGrpIdByName(card.name),
            zone = card.zone?.zoneType?.name,
            ownerSeat = ownerSeatOf(card),
        )
    }

    private fun ownerSeatOf(card: Card): Int? {
        val owner = card.owner ?: return null
        return (1..2).firstOrNull { bridge.getPlayer(SeatId(it)) == owner }
    }

    companion object {
        private val log = LoggerFactory.getLogger(CopilotProposalService::class.java)
        private const val ADVISOR_PLAN = "advisor"
        private const val SUPPLIED_PLAN = "supplied"
    }
}

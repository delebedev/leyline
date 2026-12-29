package leyline.copilot

import forge.game.card.Card
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.game.bundle.RequestBuilder
import leyline.game.state.GameBridge
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.BlockWarningType
import wotc.mtgo.gre.external.messaging.Messages.DamageRecType
import wotc.mtgo.gre.external.messaging.Messages.DeclareBlockersReq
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
    private val advisor = PromptDecisionAdvisor(policy) { bridge.cutCoordinator.openingHandDefaultAction(seatId) }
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
            val sourced =
                if (proposal.decisionSource == null && proposal.intent != "unrealizable") {
                    proposal.copy(decisionSource = PromptDecisionSource.Default.name)
                } else {
                    proposal
                }
            stampPrompt(sourced, prompt)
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
                        is SuppliedMapping.Decision -> suppliedStep(mapping.decision, prompt)
                        SuppliedMapping.StartingPlayer -> startingPlayerProposal(prompt)
                        is SuppliedMapping.Inexpressible -> CopilotProposalRealizer.unrealizable(prompt.type, seatId.value, mapping.reason)
                    }
                }.getOrElse { t ->
                    log.warn("supplied decision for {} failed: {}", prompt.type, t.message, t)
                    CopilotProposalRealizer.unrealizable(prompt.type, seatId.value, "realize failed: ${t.message}")
                }
            stampPrompt(proposal, prompt)
        }

    /**
     * Next deliverable step toward a supplied [decision] on [prompt]. Target and
     * combat declarations use the advisor's steps, but ids the prompt does not
     * offer are refused instead of filtered. An attack plan gains the creatures
     * the prompt requires to attack, as an advised plan does. A block plan is
     * sent whole and gains the blocks the prompt requires, as an advised plan
     * does; a plan that differs from the committed blocks first corrects them.
     */
    @Suppress("ElseCaseInsteadOfExhaustiveWhen") // Only target and combat decisions differ from plain realization.
    private fun suppliedStep(
        decision: SimDecision,
        prompt: GREToClientMessage,
    ): CopilotProposal {
        fun refuse(reason: String) = CopilotProposalRealizer.unrealizable(prompt.type, seatId.value, reason)
        return when (decision) {
            is SimDecision.SelectTargets -> {
                val req = prompt.selectTargetsReq
                val offered = req.targetsList.map { it.targetIdx }.toSet()
                val unknown = decision.targetGroups.keys - offered
                when {
                    unknown.isNotEmpty() -> refuse("prompt has no target group $unknown")
                    !TargetSelectionDiff.isValid(req, decision.targetGroups) ->
                        refuse("supplied targets are not legal for this prompt's target groups")
                    else -> targetStep(prompt, decision, SUPPLIED_PLAN)
                }
            }
            is SimDecision.DeclareAttackers -> {
                val req = prompt.declareAttackersReq
                val desired = decision.attackerInstanceIds.toSet()
                val unqualified = desired - CombatDeclarationDiff.qualifiedDesiredAttackers(req, desired)
                if (unqualified.isNotEmpty()) refuse("prompt does not qualify attackers $unqualified") else attackerStep(prompt, decision)
            }
            is SimDecision.DeclareBlockers -> {
                val req = prompt.declareBlockersReq
                val committed = suppliedCommittedBlocks(req, decision.assignments.keys)
                // A committed row need not offer other attackers; the prompt after its block is taken back does.
                val unqualified =
                    decision.assignments - CombatDeclarationDiff.qualifiedDesiredBlocks(req, decision.assignments).keys - committed.keys
                val correction = if (committed.isEmpty()) null else CombatDeclarationDiff.correctionStep(committed, decision.assignments)
                when {
                    unqualified.isNotEmpty() -> refuse("prompt does not offer blocks $unqualified")
                    correction != null -> proposalFor(correction, prompt).copy(combatPlan = blockPlan(req, decision.assignments))
                    // A committed required block the plan leaves out stays; the plan's own blocks are still declared.
                    else -> blockerStep(prompt, decision, committed)
                }
            }
            // A supplied submit still declares the blocks the prompt requires first.
            SimDecision.SubmitBlockers ->
                if (prompt.type == GREMessageType.DeclareBlockersReq_695e) {
                    blockerStep(prompt, NO_BLOCKS).copy(combatPlan = null)
                } else {
                    proposalFor(decision, prompt)
                }
            SimDecision.DeclareNoBlockers -> {
                val committed = suppliedCommittedBlocks(prompt.declareBlockersReq, emptySet())
                CombatDeclarationDiff.correctionStep(committed, emptyMap())?.let {
                    proposalFor(it, prompt).copy(combatPlan = blockPlan(prompt.declareBlockersReq, emptyMap()))
                } ?: noBlocksProposal(prompt)
            }
            else -> proposalFor(decision, prompt)
        }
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

            // Two-round-trip declaration: declare one desired attacker the
            // prompt has not committed per consult, Submit (stamped with this
            // prompt's msgId) once none is missing.
            GREMessageType.DeclareAttackersReq_695e -> attackersProposal(prompt)

            // Take back a block that breaks a restriction, send the complete
            // blocker plan, then add the blocks the prompt still requires one
            // at a time, then submit. The plan is checked against the
            // restrictions before it is sent, so no block returns that was
            // taken back.
            GREMessageType.DeclareBlockersReq_695e -> blockersProposal(prompt)

            else -> advisedProposal(prompt)
        }

    private fun advisedProposal(prompt: GREToClientMessage): CopilotProposal =
        when (val result = advisor.decide(prompt)) {
            is PromptDecisionResult.Chosen ->
                proposalFor(result.decision, prompt).copy(decisionSource = result.source.name).let { p ->
                    // An unrealizable proposal keeps its own failure reason.
                    result.note?.takeIf { p.intent != "unrealizable" }?.let { p.copy(reason = it) } ?: p
                }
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
        if (result is PromptDecisionResult.Chosen) return proposalFor(result.decision, prompt).copy(decisionSource = result.source.name)
        return unavailableProposal(prompt, result as PromptDecisionResult.Unavailable)
    }

    private fun targetProposal(prompt: GREToClientMessage): CopilotProposal {
        val result = advisor.decide(prompt)
        if (result is PromptDecisionResult.Unavailable) return unavailableProposal(prompt, result)
        val desired =
            (result as PromptDecisionResult.Chosen).decision as? SimDecision.SelectTargets
                ?: return CopilotProposalRealizer.unrealizable(prompt.type, seatId.value, "advisor returned a non-target decision")
        return targetStep(prompt, desired, ADVISOR_PLAN).copy(decisionSource = result.source.name)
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
        if (result is PromptDecisionResult.Unavailable) {
            // The prompt's own requirements still name attackers when the AI has no choice.
            if (CombatDeclarationDiff.requiredAttackers(prompt.declareAttackersReq).isEmpty()) return unavailableProposal(prompt, result)
            return attackerStep(prompt, SimDecision.DeclareAttackers(emptyList()))
        }
        val decision =
            (result as PromptDecisionResult.Chosen).decision as? SimDecision.DeclareAttackers
                ?: return CopilotProposalRealizer.unrealizable(prompt.type, seatId.value, "advisor returned a non-attacker decision")
        return attackerStep(prompt, decision).copy(decisionSource = result.source.name)
    }

    private fun attackerStep(
        prompt: GREToClientMessage,
        decision: SimDecision.DeclareAttackers,
    ): CopilotProposal {
        val req = prompt.declareAttackersReq
        val planned = CombatDeclarationDiff.plannedAttackers(req, decision.attackerInstanceIds.toSet())
        val committed = CombatDeclarationDiff.committedRecipients(req)
        val step = CombatDeclarationDiff.attackerStep(committed.keys, planned)
        val next = (step as? SimDecision.DeclareAttackers)?.attackerInstanceIds?.single()
        var delivery = step
        val plan = linkedMapOf<Int, Int?>()
        for (attackerId in planned) {
            val offered = req.offeredRecipients(attackerId)
            val recipient =
                decision.recipients[attackerId]
                    ?: committed[attackerId]
                    ?: offered.singleOrNull { it.type == DamageRecType.Player_a0e5 }
                    ?: offered.singleOrNull()
            if (recipient == null && offered.isEmpty() && bridge.seatIds.size == 2) {
                plan[attackerId] = null
                continue
            }
            if (recipient == null || recipient !in offered && recipient != committed[attackerId]) {
                // A missing later defender must not change delivery of the current edit.
                if (attackerId == next) {
                    val reason =
                        if (recipient == null) {
                            "Attack needs an offered defender for $attackerId"
                        } else {
                            "Defender is unavailable for $attackerId"
                        }
                    return CopilotProposalRealizer.unrealizable(prompt.type, seatId.value, reason)
                }
                continue
            }
            if (attackerId == next) {
                delivery = step.copy(recipients = mapOf(attackerId to recipient))
            }
            plan[attackerId] = recipient.recipientId ?: continue
        }
        return proposalFor(delivery, prompt).copy(combatPlan = plan.takeIf { it.size == planned.size })
    }

    private fun blockersProposal(prompt: GREToClientMessage): CopilotProposal {
        // Whatever the AI plans, declared blocks that break a restriction are taken back first.
        CombatDeclarationDiff.blockToWithdraw(prompt.declareBlockersReq)?.let {
            return proposalFor(SimDecision.UndeclareBlocker(it), prompt)
        }
        val result = advisor.decide(prompt)
        if (result is PromptDecisionResult.Unavailable) {
            // The prompt's own requirements and committed blocks still lead to a step when the AI has no choice.
            val req = prompt.declareBlockersReq
            val unnamedRequirement = req.hasRequirements && req.blockersList.none { it.mustBlock }
            if (unnamedRequirement ||
                CombatDeclarationDiff.requiredBlocks(req).isEmpty() &&
                CombatDeclarationDiff.committedBlocks(req).isEmpty()
            ) {
                return unavailableProposal(prompt, result)
            }
            val fallback = advisedBlockerStep(prompt, NO_BLOCKS)
            return fallback.copy(combatPlan = fallback.combatPlan?.takeIf { it.isNotEmpty() })
        }
        val decision = (result as PromptDecisionResult.Chosen).decision
        if (decision == SimDecision.DeclareNoBlockers) {
            return noBlocksProposal(prompt).copy(decisionSource = result.source.name)
        }
        val blockers =
            decision as? SimDecision.DeclareBlockers
                ?: return CopilotProposalRealizer.unrealizable(prompt.type, seatId.value, "advisor returned a non-blocker decision")
        return advisedBlockerStep(prompt, blockers, result.source)
    }

    /**
     * A plan that breaks a restriction gives way to the required blocks alone. The AI would plan
     * the same blocks again once they are taken back, so the plan is checked before it is declared.
     */
    private fun advisedBlockerStep(
        prompt: GREToClientMessage,
        blockers: SimDecision.DeclareBlockers,
        source: PromptDecisionSource? = null,
    ): CopilotProposal {
        val req = prompt.declareBlockersReq
        if (CombatDeclarationDiff.committedBlocks(req).isNotEmpty()) {
            // With no advisor plan the walk keeps every existing block, including voluntary ones.
            return blockerStep(prompt, blockers, retainCommitted = source == null).copy(decisionSource = source?.name)
        }
        val planned = CombatDeclarationDiff.plannedBlocks(req, CombatDeclarationDiff.qualifiedDesiredBlocks(req, blockers.assignments))
        return if (standsTogether(req, planned)) {
            blockerStep(prompt, blockers).copy(decisionSource = source?.name)
        } else {
            noBlocksProposal(prompt).copy(decisionSource = PromptDecisionSource.Default.name)
        }
    }

    /** Whether the request for a declaration of [blocks] would warn of no broken restriction. */
    private fun standsTogether(
        req: DeclareBlockersReq,
        blocks: Map<Int, Int>,
    ): Boolean = blockEcho(req, blocks)?.let { !CombatDeclarationDiff.breaksRestriction(it) } ?: true

    private fun blockEcho(
        req: DeclareBlockersReq,
        blocks: Map<Int, Int>,
    ): DeclareBlockersReq? {
        val game = bridge.getGame() ?: return null
        if (game.phaseHandler.combat == null) return null
        // The attacker can be the player choosing the defender's blocks.
        val defender =
            if (req.blockersCount == 0) {
                bridge.getPlayer(seatId)
            } else {
                req.blockersList.firstNotNullOfOrNull { cardFor(it.blockerInstanceId)?.controller }
            } ?: return null
        return RequestBuilder.buildDeclareBlockersReq(game, defender, bridge, blocks.mapValues { listOf(it.value) })
    }

    /**
     * [committed] is the declaration the plan is compared with; a supplied plan leaves out
     * committed required blocks it does not name, and those stay declared.
     */
    private fun blockerStep(
        prompt: GREToClientMessage,
        blockers: SimDecision.DeclareBlockers,
        committed: Map<Int, Int> = CombatDeclarationDiff.committedBlocks(prompt.declareBlockersReq),
        retainCommitted: Boolean = false,
    ): CopilotProposal {
        val req = prompt.declareBlockersReq
        val desired = CombatDeclarationDiff.plannedBlocks(req, CombatDeclarationDiff.qualifiedDesiredBlocks(req, blockers.assignments))
        val required = CombatDeclarationDiff.requiredBlocks(req, desired)
        val step =
            CombatDeclarationDiff.blockerStep(
                committed = committed,
                desired = desired,
                required = required,
            )
        // The request drops its warnings once the declaration is legal; a submit now would be refused and asked again.
        if (step == SimDecision.SubmitBlockers && CombatDeclarationDiff.warnsOfRefusal(req)) {
            return CopilotProposalRealizer.unrealizable(
                prompt.type,
                seatId.value,
                "the prompt still warns about the declared blocks and no required block is left to declare",
            )
        }
        val plan = if (retainCommitted) committed + desired else desired
        return proposalFor(step, prompt).copy(combatPlan = blockPlan(req, plan, required))
    }

    private fun blockPlan(
        req: DeclareBlockersReq,
        desired: Map<Int, Int>,
        required: Map<Int, Int> = CombatDeclarationDiff.requiredBlocks(req, desired),
    ): Map<Int, Int>? {
        val forced = CombatDeclarationDiff.committedRequiredBlockers(req)
        val kept = CombatDeclarationDiff.committedBlocks(req).filterKeys { it in forced && it !in desired }
        if (required.isEmpty() && kept.values.none { it in desired.values }) return kept + desired

        // Several rows can satisfy the same requirement. Ask Forge again after each addition.
        val plan = (kept + desired).toMutableMap()
        var echo = blockEcho(req, plan) ?: return snapshotBlockPlan(req, plan, required)
        val stillForced = CombatDeclarationDiff.committedRequiredBlockers(echo)
        for ((blocker, attacker) in kept) {
            if (attacker in desired.values && blocker !in stillForced) plan.remove(blocker)
        }
        if (plan.size < kept.size + desired.size) echo = blockEcho(req, plan) ?: return null
        while (true) {
            val next = CombatDeclarationDiff.requiredBlocks(echo).entries.firstOrNull() ?: return plan
            if (plan.put(next.key, next.value) != null) return null
            echo = blockEcho(req, plan) ?: return null
        }
    }

    /** Without live combat, only the request distinguishes a shared requirement from individual ones. */
    private fun snapshotBlockPlan(
        req: DeclareBlockersReq,
        plan: MutableMap<Int, Int>,
        required: Map<Int, Int>,
    ): Map<Int, Int> {
        val warnings = req.blockWarningsList.groupBy({ it.type }, { it.instanceId })
        for ((blocker, attacker) in required) {
            val covered = attacker in plan.values && attacker in warnings[BlockWarningType.MustBeBlocked].orEmpty()
            if (!covered ||
                blocker in warnings[BlockWarningType.MustBlock].orEmpty() ||
                attacker in warnings[BlockWarningType.MustBeBlockedByAll].orEmpty()
            ) {
                plan.putIfAbsent(blocker, attacker)
            }
        }
        return plan
    }

    /** No blocks of its own: submit as is, or first declare the blocks the prompt requires. */
    private fun noBlocksProposal(prompt: GREToClientMessage): CopilotProposal {
        val req = prompt.declareBlockersReq
        val met = CombatDeclarationDiff.requiredBlocks(req).isEmpty() && !CombatDeclarationDiff.warnsOfRefusal(req)
        if (!met) return blockerStep(prompt, NO_BLOCKS)
        return proposalFor(SimDecision.DeclareNoBlockers, prompt).copy(combatPlan = blockPlan(req, emptyMap()))
    }

    /**
     * Committed blocks a supplied plan answers for: required blocks the walk
     * added are not part of the plan unless it names their blocker.
     */
    private fun suppliedCommittedBlocks(
        req: DeclareBlockersReq,
        supplied: Set<Int>,
    ): Map<Int, Int> {
        val required = CombatDeclarationDiff.committedRequiredBlockers(req)
        return CombatDeclarationDiff.committedBlocks(req).filterKeys { it in supplied || it !in required }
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
                    !prompt.isAttackManaPayment() &&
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
            opponentSeat = bridge.seatIds.singleOrNull { it != seatId }?.value,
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

    private fun cardFor(instanceId: Int): Card? = bridge.getForgeCardId(InstanceId(instanceId))?.let { bridge.findCard(it) }

    private fun resolveEntity(instanceId: Int): EntityRef {
        val card =
            cardFor(instanceId)
                ?: return EntityRef(instanceId = instanceId, kind = "player")
        return EntityRef(
            instanceId = instanceId,
            kind = "card",
            name = card.name,
            grpId = bridge.cardRepository.grpIdOf(card),
            zone = card.zone?.zoneType?.name,
            ownerSeat = ownerSeatOf(card),
        )
    }

    private fun ownerSeatOf(card: Card): Int? {
        val owner = card.owner ?: return null
        return bridge.seatOf(owner)?.value
    }

    companion object {
        private val log = LoggerFactory.getLogger(CopilotProposalService::class.java)
        private const val ADVISOR_PLAN = "advisor"
        private const val SUPPLIED_PLAN = "supplied"
        private val NO_BLOCKS = SimDecision.DeclareBlockers(emptyMap())
    }
}

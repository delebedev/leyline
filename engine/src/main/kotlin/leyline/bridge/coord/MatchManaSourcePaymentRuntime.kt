package leyline.bridge.coord

import forge.game.card.Card
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import leyline.bridge.handoff.FinalManaSourcePaymentValue
import leyline.bridge.handoff.ManaSourcePaymentCommandReceipt
import leyline.bridge.handoff.ManaSourcePaymentKind
import leyline.bridge.handoff.ManaSourcePaymentManaAbilityValue
import leyline.bridge.handoff.ManaSourcePaymentResult
import leyline.bridge.handoff.ManaSourcePaymentRuntime
import leyline.bridge.handoff.ManaSourcePaymentShardValue
import leyline.bridge.handoff.ManaSourcePaymentTimeoutException
import leyline.bridge.handoff.ManaSourcePaymentWindowValue
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.PromptSideEffect
import leyline.bridge.handoff.PublishedManaSourcePaymentInteraction
import leyline.bridge.types.SeatId
import leyline.game.PendingPromptCut
import leyline.game.PlaybackTerminalFailure
import leyline.game.PromptMaterializationDiagnostic
import leyline.game.bundle.LogicalSequencePlanner
import leyline.game.data.KeywordAbilityIds
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Exact iterative mana-source payment lifecycle beneath [MatchCutCoordinator]. */
internal class MatchManaSourcePaymentRuntime(
    private val owner: MatchCutCoordinator,
    private val runtimeSeat: SeatId,
) : ManaSourcePaymentRuntime,
    PromptTerminalCutOwner,
    PromptReconnectOwner {
    private sealed interface Command {
        val reply: CompletableFuture<ManaSourcePaymentCommandReceipt>

        data class Select(
            val interactionId: String,
            val gameStateId: Int,
            val optionIndices: List<Int>,
            override val reply: CompletableFuture<ManaSourcePaymentCommandReceipt> = CompletableFuture(),
        ) : Command

        data class Complete(
            val interactionId: String,
            val gameStateId: Int,
            val optionIndices: List<Int>,
            override val reply: CompletableFuture<ManaSourcePaymentCommandReceipt> = CompletableFuture(),
        ) : Command

        data class ActivateMana(
            val interactionId: String,
            val gameStateId: Int,
            val ability: ManaSourcePaymentManaAbilityValue,
            val selectedColor: Byte?,
            override val reply: CompletableFuture<ManaSourcePaymentCommandReceipt> = CompletableFuture(),
        ) : Command

        data class Cancel(
            val interactionId: String,
            val gameStateId: Int,
            override val reply: CompletableFuture<ManaSourcePaymentCommandReceipt> = CompletableFuture(),
        ) : Command

        data class Terminal(
            val cause: Throwable,
            override val reply: CompletableFuture<ManaSourcePaymentCommandReceipt> = CompletableFuture(),
        ) : Command
    }

    private data class Window(
        val interactionId: String,
        val handlesByOption: Map<Int, Card>,
        val payingAbility: SpellAbility?,
        val payer: Player?,
        var manaAbilities: Map<ManaSourcePaymentManaAbilityValue, SpellAbility>,
        val exchange: InteractiveCommandExchange<Command, ManaSourcePaymentCommandReceipt>,
        var value: ManaSourcePaymentWindowValue,
        var published: PublishedManaSourcePaymentInteraction,
        var cut: PendingPromptCut<ManaSourcePaymentWindowValue>,
        var optionByInstanceId: Map<Int, Int>,
    )

    private data class Publication(
        val published: PublishedManaSourcePaymentInteraction,
        val cut: PendingPromptCut<ManaSourcePaymentWindowValue>,
        val optionByInstanceId: Map<Int, Int>,
    )

    private val capture = ManaSourcePaymentWindowCapture(owner)
    private val nextDeliveryToken = AtomicLong()
    private var window: Window? = null

    internal var beforeInstall: (() -> Unit)? = null
    internal var afterInstall: (() -> Unit)? = null
    internal var afterCommandEnqueue: (() -> Unit)? = null
    internal var beforeActivation: (() -> Unit)? = null
    internal var beforeTimeoutClaim: (() -> Unit)? = null
    internal var afterDeliveryCutLookup: (() -> Unit)? = null
    internal var beforeDeliveryRelease: (() -> Unit)? = null

    override fun awaitPayment(
        request: PromptRequest,
        candidateHandles: List<Card>,
        timeoutMs: Long?,
        payingAbility: SpellAbility?,
        payer: Player?,
    ): ManaSourcePaymentResult {
        val initial =
            try {
                capture.initial(request, candidateHandles, payingAbility, payer)
            } catch (ex: Exception) {
                owner.failPrompt(ex)
            }
        if (settled(initial.value)) return paid(initial.value)
        val interactionId = UUID.randomUUID().toString()
        lateinit var pending: Window
        publish(interactionId, initial.value) { publication ->
            check(window == null) { "A mana-source payment is already pending" }
            pending =
                Window(
                    interactionId = interactionId,
                    handlesByOption = initial.handlesByOption,
                    payingAbility = payingAbility,
                    payer = payer,
                    manaAbilities = initial.manaAbilities,
                    exchange =
                        InteractiveCommandExchange(
                            deadlineNanos = timeoutMs?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) },
                            nextDeliveryToken = nextDeliveryToken::incrementAndGet,
                            replyOf = Command::reply,
                            departure = owner.bridge.departure(runtimeSeat),
                        ),
                    value = initial.value,
                    published = publication.published,
                    cut = publication.cut,
                    optionByInstanceId = publication.optionByInstanceId,
                )
            window = pending
        }
        owner.bridge.prioritySignal.signal()
        return try {
            awaitCommands(pending)
        } catch (ex: ManaSourcePaymentTimeoutException) {
            throw ex
        } catch (ex: PlaybackTerminalFailure) {
            throw ex
        } catch (ex: Exception) {
            owner.failPrompt(ex, pending.cut)
        }
    }

    override fun recordFinalPayment(value: FinalManaSourcePaymentValue) {
        if (value.kind == ManaSourcePaymentKind.Waterbend) return
        synchronized(owner.feedLock) {
            owner.ensureOpen()
            if (value.payments.isEmpty()) {
                owner.bridge
                    .promptBridge(runtimeSeat)
                    .journal
                    .clearConvokePayments(value.sourceForgeCardId)
            } else {
                recordPaymentFacts(value)
            }
        }
    }

    override fun current(): PublishedManaSourcePaymentInteraction? =
        synchronized(owner.feedLock) {
            window?.takeUnless { it.exchange.inFlight != null || it.exchange.delivery != null }?.published
        }

    /** The spell or ability the open payment pays for. */
    internal fun payingAbility(): SpellAbility? = synchronized(owner.feedLock) { window?.payingAbility }

    /** The Forge ids of the permanents already chosen for the open payment. */
    internal fun chosenPermanents(): Set<Int> =
        synchronized(owner.feedLock) {
            window
                ?.value
                ?.selections
                .orEmpty()
                .mapTo(mutableSetOf()) { it.forgeCardId.value }
        }

    fun select(
        interactionId: String,
        gameStateId: Int,
        instanceIds: List<Int>,
    ): ManaSourcePaymentCommandReceipt? = submitSelection(interactionId, gameStateId, instanceIds, complete = false)

    fun complete(
        interactionId: String,
        gameStateId: Int,
        instanceIds: List<Int>,
    ): ManaSourcePaymentCommandReceipt? = submitSelection(interactionId, gameStateId, instanceIds, complete = true)

    fun cancel(
        interactionId: String,
        gameStateId: Int,
    ): ManaSourcePaymentCommandReceipt? = submit(Command.Cancel(interactionId, gameStateId))

    /** Send the open payment again after a refused reply, with nothing more paid. Null when it is over. */
    fun askAgain(asked: PublishedManaSourcePaymentInteraction): ManaSourcePaymentCommandReceipt? =
        submit(Command.Select(asked.interactionId, asked.gameStateId, emptyList()))

    /**
     * The player activated one of the window's offered mana abilities. True when the command was admitted.
     * Activation can ask the player something, and the session thread that delivers the question must not
     * wait here for it: the caller waits for the next horizon, the question or the reissued payment.
     */
    fun activateMana(
        interactionId: String,
        gameStateId: Int,
        instanceId: Int,
        abilityGrpId: Int,
        selectedColor: Byte?,
    ): Boolean =
        synchronized(owner.feedLock) {
            owner.ensureOpen()
            val pending = matching(interactionId, gameStateId) ?: return@synchronized false
            val ability =
                pending.value.manaAbilities.firstOrNull {
                    it.action.instanceId == instanceId && (abilityGrpId == 0 || it.action.abilityGrpId == abilityGrpId)
                } ?: return@synchronized false
            pending.exchange.admitLocked(Command.ActivateMana(interactionId, gameStateId, ability, selectedColor))
            afterCommandEnqueue?.invoke()
            true
        }

    fun acknowledgeDelivery(
        interactionId: String,
        token: Long,
    ): Boolean {
        val delivery =
            synchronized(owner.feedLock) {
                val pending = window?.takeIf { it.interactionId == interactionId } ?: return@synchronized null
                pending.exchange.acknowledgeLocked(token)
            } ?: return false
        delivery.awaitRelease()
        return true
    }

    override fun terminalCutCandidateLocked(): PromptTerminalCutCandidate? =
        window
            ?.cut
            ?.let { PromptTerminalCutCandidate(PromptTerminalPriority.ManaSourcePayment, it) }
            .also { afterDeliveryCutLookup?.invoke() }

    override fun reconnectHorizonLocked(): PromptReconnectHorizon? {
        val pending = window?.takeIf { it.exchange.inFlight == null && it.exchange.delivery == null } ?: return null
        val request = promptRequest(pending.cut.messages, runtimeSeat) ?: return null
        return PromptReconnectHorizon(PromptTerminalPriority.ManaSourcePayment, request) { resent, batch ->
            check(window === pending && pending.exchange.inFlight == null) { "Mana-source payment changed during reconnect" }
            pending.published = pending.published.copy(gameStateId = resent.gameStateId)
            pending.cut = pending.cut.copy(gameStateId = resent.gameStateId, messages = batch, transition = null)
        }
    }

    override fun terminate(cause: Throwable) {
        synchronized(owner.feedLock) {
            val pending = window ?: return
            pending.exchange.terminateLocked(cause, Command.Terminal(cause))
            window = null
        }
    }

    override fun reset() {
        synchronized(owner.feedLock) { window = null }
    }

    private fun submitSelection(
        interactionId: String,
        gameStateId: Int,
        instanceIds: List<Int>,
        complete: Boolean,
    ): ManaSourcePaymentCommandReceipt? {
        if ((!complete && instanceIds.isEmpty()) || instanceIds.size != instanceIds.distinct().size) return null
        val command =
            synchronized(owner.feedLock) {
                owner.ensureOpen()
                val pending = matching(interactionId, gameStateId) ?: return@synchronized null
                val options = instanceIds.map { pending.optionByInstanceId[it] ?: return@synchronized null }
                if (pending.value.selections.size + options.size > pending.value.maxSelection) return@synchronized null
                if (!canPayFrozenShards(pending.value, options)) return@synchronized null
                if (complete) Command.Complete(interactionId, gameStateId, options) else Command.Select(interactionId, gameStateId, options)
            } ?: return null
        return submit(command)
    }

    private fun submit(command: Command): ManaSourcePaymentCommandReceipt? {
        val pending =
            synchronized(owner.feedLock) {
                owner.ensureOpen()
                val current = matching(command) ?: return null
                current.exchange.admitLocked(command)
                afterCommandEnqueue?.invoke()
                current
            }
        return pending.exchange.awaitReply(command)
    }

    private fun awaitCommands(pending: Window): ManaSourcePaymentResult {
        while (true) {
            val command = nextCommand(pending)
            when (command) {
                is Command.Select -> {
                    val next =
                        capture.select(pending.value, pending.handlesByOption, command.optionIndices, pending.payingAbility, pending.payer)
                    if (settled(next.value)) return complete(pending, command, next.value)
                    republish(pending, command, next)
                }
                is Command.ActivateMana -> {
                    val next = activateMana(pending, command)
                    // Floating mana that pays the whole rest ends the payment, as paying the last symbol does.
                    if (next.value.manaCost.isEmpty() || settled(next.value)) {
                        return complete(pending, command, next.value)
                    }
                    reissue(pending, command, next)
                }
                is Command.Complete -> {
                    val value =
                        capture
                            .select(
                                pending.value,
                                pending.handlesByOption,
                                command.optionIndices,
                                pending.payingAbility,
                                pending.payer,
                            ).value
                    return complete(pending, command, value)
                }
                is Command.Cancel -> return cancel(pending, command)
                is Command.Terminal -> throw command.cause
            }
        }
    }

    /**
     * Whether a payment that takes the spell or ability back on Cancel is over without another request: nothing
     * is left to pay, or the request would offer nothing and mana pays the rest. The client has only Cancel to
     * send for such a request.
     */
    private fun settled(value: ManaSourcePaymentWindowValue): Boolean =
        value.kind in SETTLED_WITHOUT_ASKING &&
            (value.manaCost.isEmpty() || (value.candidates.isEmpty() && value.manaAbilities.isEmpty() && value.manaPaysRest))

    /** Declining an optional payment lets the resolution go on with the cost unpaid. Any other payment is abandoned. */
    private fun cancel(
        pending: Window,
        command: Command.Cancel,
    ): ManaSourcePaymentResult {
        val value = pending.value
        val declined = value.kind == ManaSourcePaymentKind.OptionalPayment
        val kept = declined || value.kind == ManaSourcePaymentKind.AttackTax
        val result = complete(pending, command, if (kept) value else value.copy(selections = emptyList()))
        return result.copy(declined = declined, cancelled = !declined)
    }

    /** Forge activates the offered mana ability; its mana floats until Forge pays the rest of the cost. */
    private fun activateMana(
        pending: Window,
        command: Command.ActivateMana,
    ): ManaSourcePaymentWindowCapture.Built {
        beforeActivation?.invoke()
        val player = checkNotNull(pending.payer) { "Mana abilities are offered only for a paying player" }
        val manaAbility = checkNotNull(pending.manaAbilities[command.ability]) { "Offered mana ability has no Forge ability" }
        activateMana(pending, command.ability, manaAbility, command.selectedColor, player)
        return capture.select(pending.value, pending.handlesByOption, emptyList(), pending.payingAbility, pending.payer)
    }

    private fun activateMana(
        pending: Window,
        offer: ManaSourcePaymentManaAbilityValue,
        ability: SpellAbility,
        color: Byte?,
        player: Player,
    ): Boolean {
        val reversible = pending.value.kind != ManaSourcePaymentKind.OptionalPayment && capture.canReverseMana(ability, player)
        if (pending.value.kind == ManaSourcePaymentKind.AttackTax && !reversible) return false
        val activated =
            SpellExecutor(player.game, player, owner.bridge.promptBridge(runtimeSeat))
                .activateMana(offer.forgeCardId, selectedColor = color, offeredAbility = ability)
        // Forge untaps the source when the payment is taken back.
        if (activated && reversible) {
            checkNotNull(pending.payingAbility).payingManaAbilities.add(ability)
        }
        return activated
    }

    private fun attackAutoTap(
        pending: Window,
        value: ManaSourcePaymentWindowValue,
    ) {
        val player = checkNotNull(pending.payer)
        val plan = value.autoTapSolution ?: return
        for (step in plan.autoTapActionsList) {
            val (offer, ability) =
                pending.manaAbilities.entries.singleOrNull {
                    it.key.action.instanceId == step.instanceId && it.key.action.abilityGrpId == step.abilityGrpId
                } ?: return
            val response =
                offer.action
                    .toBuilder()
                    .clearManaPaymentOptions()
                    .addManaPaymentOptions(step.manaPaymentOption)
                    .build()
            if (!activateMana(pending, offer, ability, selectedManaColor(response), player)) return
        }
    }

    private fun republish(
        pending: Window,
        command: Command,
        built: ManaSourcePaymentWindowCapture.Built,
    ) {
        lateinit var delivery: CommandDelivery
        publishNext(pending, command, built) {
            delivery = pending.exchange.beginDeliveryLocked()
            command.reply.complete(ManaSourcePaymentCommandReceipt(pending.interactionId, completed = false, delivery.token))
        }
        delivery.awaitAcknowledgement()
        beforeDeliveryRelease?.invoke()
        synchronized(owner.feedLock) {
            if (window === pending) pending.exchange.clearDeliveryLocked()
            delivery.released.complete(Unit)
        }
    }

    /** Publish the payment again for a command no thread waits on: the next horizon delivers it. */
    private fun reissue(
        pending: Window,
        command: Command,
        built: ManaSourcePaymentWindowCapture.Built,
    ) {
        publishNext(pending, command, built) { pending.exchange.clearDeliveryLocked() }
        owner.bridge.prioritySignal.signal()
    }

    private fun publishNext(
        pending: Window,
        command: Command,
        built: ManaSourcePaymentWindowCapture.Built,
        onInstalled: () -> Unit,
    ) {
        val next = built.value
        publish(
            interactionId = pending.interactionId,
            value = next,
            beforePrepare = { recordPaymentFacts(next) },
        ) { publication ->
            check(window === pending && pending.exchange.inFlight === command)
            pending.value = next
            pending.manaAbilities = built.manaAbilities
            pending.published = publication.published
            pending.cut = publication.cut
            pending.optionByInstanceId = publication.optionByInstanceId
            onInstalled()
        }
    }

    private fun complete(
        pending: Window,
        command: Command,
        finalValue: ManaSourcePaymentWindowValue,
    ): ManaSourcePaymentResult {
        if (finalValue.kind == ManaSourcePaymentKind.AttackTax && command is Command.Complete && finalValue.manaCost.isNotEmpty()) {
            attackAutoTap(pending, finalValue)
        }
        synchronized(owner.feedLock) {
            owner.ensureOpen()
            check(window === pending && pending.exchange.inFlight === command)
            recordPaymentFacts(finalValue)
            window = null
            command.reply.complete(ManaSourcePaymentCommandReceipt(pending.interactionId, completed = true))
        }
        return paid(finalValue)
    }

    private fun paid(value: ManaSourcePaymentWindowValue): ManaSourcePaymentResult =
        ManaSourcePaymentResult(
            value.selections.map { it.originalOptionIndex },
            value.selections.map { ManaSourcePaymentShardValue(it.originalOptionIndex, it.costColors) },
        )

    private fun publish(
        interactionId: String,
        value: ManaSourcePaymentWindowValue,
        beforePrepare: () -> Unit = {},
        onPublished: (Publication) -> Unit,
    ): Publication =
        synchronized(owner.feedLock) {
            owner.ensureOpen()
            val prior = owner.bridge.projectionStateSnapshot()
            val planner = LogicalSequencePlanner(prior.sequence)
            val game = owner.bridge.getGame() ?: owner.fail(IllegalStateException("Game unavailable"))
            val routes = owner.viewerRoutes(runtimeSeat)
            val playerRoute = routes.single { it.viewer.role == leyline.game.state.ProjectionViewerRole.Player }
            val diagnostic = PromptMaterializationDiagnostic(interactionId, value)
            val prepared =
                try {
                    beforePrepare()
                    playerRoute.builder.prepareManaSourcePayment(game, planner, value, routes)
                } catch (ex: Exception) {
                    owner.failPrompt(ex, diagnostic = diagnostic)
                }
            val player = prepared.player
            val published =
                PublishedManaSourcePaymentInteraction(
                    interactionId,
                    checkNotNull(player.bundle.actionGameStateId),
                    value.kind,
                    manaPaysRest = value.manaPaysRest,
                )
            val exact =
                PendingPromptCut(
                    interactionId,
                    published.gameStateId,
                    value,
                    player.bundle.messages,
                    player.transition,
                )
            val projection = player.transition.nextState
            val optionEntries =
                value.candidates.map { candidate ->
                    val instanceId =
                        projection.identities.keyToInstanceId[candidate.forgeCardId]?.value
                            ?: owner.failPrompt(
                                IllegalStateException("Mana-source candidate ${candidate.forgeCardId.value} was not projected"),
                                exact,
                            )
                    instanceId to candidate.originalOptionIndex
                }
            val optionByInstanceId = optionEntries.toMap()
            if (optionByInstanceId.size != optionEntries.size) {
                owner.failPrompt(IllegalStateException("Mana-source candidates have ambiguous client identities"), exact)
            }
            val publication = Publication(published, exact, optionByInstanceId)
            owner.cutInstaller.install(
                PreparedCut.prepareForViewers(
                    prior = prior,
                    planner = planner,
                    outputs = prepared.viewers.map { PreparedViewerOutput(it.seatId, it.batches) },
                    projection = prepared.transition,
                    closesPlaybackFrame = prepared.closesPlaybackFrame,
                    playbackOwnerSeatId = runtimeSeat.takeIf { prepared.closesPlaybackFrame },
                ),
                CutInstallHooks(beforeInstall = beforeInstall, afterInstall = afterInstall),
                onInstalled = { onPublished(publication) },
            ) { ex -> owner.failPrompt(ex, exact) }
            publication
        }

    private fun nextCommand(pending: Window): Command =
        pending.exchange.next {
            beforeTimeoutClaim?.invoke()
            synchronized(owner.feedLock) {
                if (window === pending && !pending.exchange.queuedLocked()) {
                    window = null
                    // An optional payment nobody answered is declined, as the yes-or-no question it replaces was.
                    throw ManaSourcePaymentTimeoutException(
                        paid(pending.value).copy(
                            declined = pending.value.kind == ManaSourcePaymentKind.OptionalPayment,
                            cancelled = pending.value.kind == ManaSourcePaymentKind.AttackTax,
                        ),
                    )
                }
            }
            pending.exchange.takeQueued()
        }

    private fun matching(
        interactionId: String,
        gameStateId: Int,
    ): Window? {
        val pending = window ?: return null
        if (pending.exchange.inFlight != null || pending.exchange.delivery != null) return null
        if (pending.published.interactionId != interactionId || pending.published.gameStateId != gameStateId) return null
        return pending
    }

    private fun matching(command: Command): Window? =
        when (command) {
            is Command.Select -> matching(command.interactionId, command.gameStateId)
            is Command.Complete -> matching(command.interactionId, command.gameStateId)
            is Command.ActivateMana -> null
            is Command.Cancel -> matching(command.interactionId, command.gameStateId)
            is Command.Terminal -> null
        }

    private fun canPayFrozenShards(
        value: ManaSourcePaymentWindowValue,
        options: List<Int>,
    ): Boolean {
        val candidates = value.candidates.associateBy { it.originalOptionIndex }
        val requested = options.map { candidates[it]?.costColors ?: return false }.groupingBy { it }.eachCount()
        val available = value.manaCost.toMap()
        return requested.all { (color, count) -> count <= available.getOrDefault(color, 0) }
    }

    private fun recordPaymentFacts(value: ManaSourcePaymentWindowValue) {
        if (value.kind == ManaSourcePaymentKind.Waterbend || value.selections.isEmpty()) return
        val source = value.sourceForgeCardId ?: return
        val substitutionGrpId =
            if (value.kind == ManaSourcePaymentKind.Improvise) KeywordAbilityIds.IMPROVISE else KeywordAbilityIds.CONVOKE
        val paymentAbilityGrpId =
            if (value.kind == ManaSourcePaymentKind.Improvise) KeywordAbilityIds.IMPROVISE else KeywordAbilityIds.CONVOKE_PAYMENT
        owner.bridge
            .promptBridge(runtimeSeat)
            .journal
            .record(
                PromptSideEffect.ConvokePayments(
                    sourceForgeCardId = source,
                    payments =
                        value.selections.map {
                            PromptSideEffect.ConvokePayment(
                                paymentForgeCardId = it.forgeCardId,
                                color = it.paymentColor.number,
                                substitutionGrpId = substitutionGrpId,
                                paymentAbilityGrpId = paymentAbilityGrpId,
                            )
                        },
                ),
            )
    }

    private fun recordPaymentFacts(value: FinalManaSourcePaymentValue) {
        val substitutionGrpId =
            if (value.kind == ManaSourcePaymentKind.Improvise) KeywordAbilityIds.IMPROVISE else KeywordAbilityIds.CONVOKE
        val paymentAbilityGrpId =
            if (value.kind == ManaSourcePaymentKind.Improvise) KeywordAbilityIds.IMPROVISE else KeywordAbilityIds.CONVOKE_PAYMENT
        owner.bridge
            .promptBridge(runtimeSeat)
            .journal
            .record(
                PromptSideEffect.ConvokePayments(
                    sourceForgeCardId = value.sourceForgeCardId,
                    payments =
                        value.payments.map {
                            PromptSideEffect.ConvokePayment(
                                paymentForgeCardId = it.paymentForgeCardId,
                                color = it.paymentColor.number,
                                substitutionGrpId = substitutionGrpId,
                                paymentAbilityGrpId = paymentAbilityGrpId,
                            )
                        },
                ),
            )
    }

    private companion object {
        /** An optional payment that floating mana covers is still asked, as the player may decline it. */
        val SETTLED_WITHOUT_ASKING =
            setOf(ManaSourcePaymentKind.Convoke, ManaSourcePaymentKind.Improvise, ManaSourcePaymentKind.Waterbend)
    }
}

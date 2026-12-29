package leyline.bridge.coord

import forge.game.Game
import forge.game.GameEntity
import forge.game.card.Card
import forge.game.card.CardCollectionView
import leyline.bridge.handoff.BlockingInteraction
import leyline.bridge.handoff.BlockingInteractionRuntime
import leyline.bridge.handoff.DamageAssignmentCommand
import leyline.bridge.handoff.OpeningHandAnswer
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.game.PendingPromptCut
import leyline.game.bundle.BlockingInteractionMaterializer
import leyline.game.bundle.BundleBuilder
import leyline.game.bundle.LogicalSequencePlanner
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

data class PublishedBlockingInteraction(
    val interactionId: String,
    val gameStateId: Int,
    val interaction: BlockingInteraction,
)

/** Blocking prompt handles and value answers beneath [MatchCutCoordinator]. */
internal class MatchBlockingInteractionRuntime(
    private val owner: MatchCutCoordinator,
    private val runtimeSeat: SeatId,
) : BlockingInteractionRuntime,
    PromptTerminalCutOwner,
    PromptReconnectOwner {
    private sealed interface Answer {
        data class CardName(
            val value: String,
        ) : Answer

        data class Optional(
            val accepted: Boolean,
        ) : Answer

        data class Numeric(
            val value: Int,
        ) : Answer

        data class Damage(
            val assignments: List<DamageAssignmentValue>,
        ) : Answer

        data class OpeningHand(
            val answer: OpeningHandAnswer,
        ) : Answer
    }

    private data class DamageAssignmentValue(
        val attackerId: ForgeCardId,
        val assignments: Map<ForgeCardId?, Int>,
    )

    private data class PublishedDamageAssigner(
        val attackerInstanceId: Int,
        val attackerId: ForgeCardId,
        val totalDamage: Int,
        val slots: List<PublishedDamageSlot>,
    )

    private data class PublishedDamageSlot(
        val instanceId: Int,
        val minDamage: Int,
        val maxDamage: Int,
        val targetId: ForgeCardId?,
    )

    private data class Window(
        var published: PublishedBlockingInteraction,
        var cut: PendingPromptCut<BlockingInteraction>,
        val future: CompletableFuture<Answer>,
        val damageCards: Map<ForgeCardId, Card> = emptyMap(),
        val damageAssigners: List<PublishedDamageAssigner> = emptyList(),
    ) {
        /** The engine waits for an answer until this instant; a re-sent request starts the wait again. */
        @Volatile var deadlineNanos: Long = 0

        /** Null waits until the player answers or the match closes. */
        var timeoutMs: Long? = null

        fun restartDeadline() {
            timeoutMs?.let { deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) }
        }

        fun remainingMs(): Long = maxOf(0, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()))
    }

    private val log = LoggerFactory.getLogger(MatchBlockingInteractionRuntime::class.java)
    private var window: Window? = null
    private val damageCache = mutableMapOf<ForgeCardId, DamageAssignmentValue>()

    private val departure get() = owner.bridge.departure(runtimeSeat)

    internal var beforeInstall: (() -> Unit)? = null
    internal var afterMaterialization: (() -> Unit)? = null
    internal var beforeTimeoutClaim: (() -> Unit)? = null

    override fun awaitOptional(
        interaction: BlockingInteraction.Optional,
        timeoutMs: Long?,
        defaultOnTimeout: Boolean,
    ): Boolean =
        awaitOptional(
            interaction = interaction,
            sourceCard = null,
            timeoutMs = timeoutMs,
            defaultOnTimeout = defaultOnTimeout,
        )

    override fun awaitOptional(
        interaction: BlockingInteraction.Optional,
        sourceCard: Card?,
        timeoutMs: Long?,
        defaultOnTimeout: Boolean,
    ): Boolean {
        if (departure.left) return defaultOnTimeout
        val pending =
            publish(interaction, sourceCard = sourceCard) { feed, _, planner ->
                feed.builder.generalOptionalInteractionBundle(planner, interaction)
            }
        return try {
            val accepted = (await(pending, timeoutMs) as Answer.Optional).accepted
            // Marked here, on the engine thread, so the next priority check always sees the answer;
            // a mark from the session thread could land after that check.
            owner.bridge.prioritySignal.markPromptResolved()
            accepted
        } catch (_: TimeoutException) {
            defaultOnTimeout
        } finally {
            clear(pending)
        }
    }

    override fun publishCardCopyCreated(copy: forge.game.card.Card) = owner.publishCardCopyCreated(copy)

    /** An answer, the player leaving or match termination completes the window; reconnect re-serves it meanwhile. */
    override fun awaitCardName(interaction: BlockingInteraction.CardName): String {
        if (departure.left) throw TimeoutException("The player left the game")
        val pending = publish(interaction) { feed, _, planner -> feed.builder.cardNameInteractionBundle(planner, interaction) }
        return try {
            (await(pending, timeoutMs = null) as Answer.CardName).value
        } finally {
            clear(pending)
        }
    }

    override fun awaitNumeric(
        interaction: BlockingInteraction.Numeric,
        timeoutMs: Long?,
    ): Int {
        if (departure.left) return interaction.defaultValue
        val pending = publish(interaction) { feed, _, planner -> feed.builder.numericInteractionBundle(planner, interaction) }
        return try {
            (await(pending, timeoutMs) as Answer.Numeric).value
        } catch (_: TimeoutException) {
            interaction.defaultValue
        } finally {
            clear(pending)
        }
    }

    override fun awaitOpeningHandActions(
        interaction: BlockingInteraction.OpeningHandActions,
        timeoutMs: Long?,
    ): OpeningHandAnswer {
        if (departure.left) return interaction.defaultAnswer
        val pending = publish(interaction) { feed, game, planner -> feed.builder.openingHandActionsBundle(game, planner, interaction) }
        return try {
            (await(pending, timeoutMs) as Answer.OpeningHand).answer
        } catch (_: TimeoutException) {
            interaction.defaultAnswer
        } finally {
            clear(pending)
        }
    }

    override fun awaitDamage(
        interaction: BlockingInteraction.Damage,
        attacker: Card,
        blockers: CardCollectionView,
        defender: GameEntity?,
        timeoutMs: Long?,
        fallback: () -> MutableMap<Card?, Int>?,
    ): MutableMap<Card?, Int>? {
        synchronized(owner.feedLock) {
            owner.ensureOpen()
            damageCache.clear()
        }
        if (departure.left) return fallback()
        val cards = (listOf(attacker) + blockers + listOfNotNull(defender as? Card)).associateBy { ForgeCardId(it.id) }
        val defendingPlayer =
            defender as? forge.game.player.Player ?: attacker.game.phaseHandler.combat
                ?.getDefenderPlayerByAttacker(attacker)
        val addressedInteraction = interaction.withDefenderSeat(owner.bridge.seatOf(defendingPlayer)?.value)
        val lethal = blockers.associate { ForgeCardId(it.id) to it.getExcessDamageValue(interaction.hasDeathtouch) }
        val pending =
            publish(addressedInteraction, cards) { feed, _, planner ->
                feed.builder.damageInteractionBundle(planner, addressedInteraction, lethal)
            }
        return try {
            val answer = await(pending, timeoutMs) as Answer.Damage
            synchronized(owner.feedLock) {
                owner.ensureOpen()
                val first = answer.assignments.firstOrNull { it.attackerId == interaction.attackerId } ?: return mutableMapOf()
                answer.assignments.filter { it.attackerId != interaction.attackerId }.forEach { assignment ->
                    damageCache[assignment.attackerId] = assignment
                }
                resolveDamageMap(pending.damageCards, first.assignments)
            }
        } catch (_: TimeoutException) {
            fallback()
        } finally {
            clear(pending)
        }
    }

    override fun takeCachedDamage(
        attacker: Card,
        blockers: CardCollectionView,
    ): MutableMap<Card?, Int>? =
        synchronized(owner.feedLock) {
            owner.ensureOpen()
            val assignment = damageCache.remove(ForgeCardId(attacker.id)) ?: return@synchronized null
            val cards = (listOf(attacker) + blockers).associateBy { ForgeCardId(it.id) }
            resolveDamageMap(cards, assignment.assignments)
        }

    override fun cacheDamage(
        attacker: Card,
        division: Map<Card?, Int>,
        defender: GameEntity?,
    ) {
        synchronized(owner.feedLock) {
            owner.ensureOpen()
            val defenderId = (defender as? Card)?.let { ForgeCardId(it.id) }
            damageCache[ForgeCardId(attacker.id)] =
                DamageAssignmentValue(
                    ForgeCardId(attacker.id),
                    division.entries.associateTo(linkedMapOf()) { (card, amount) ->
                        (card?.let { ForgeCardId(it.id) } ?: defenderId) to
                            amount
                    },
                )
        }
    }

    override fun current(): PublishedBlockingInteraction? =
        synchronized(owner.feedLock) { window?.takeUnless { it.future.isDone }?.published }

    override fun reconnectHorizonLocked(): PromptReconnectHorizon? {
        val pending = window?.takeUnless { it.future.isDone } ?: return null
        val request = promptRequest(pending.cut.messages, runtimeSeat) ?: return null
        return PromptReconnectHorizon(PromptTerminalPriority.Blocking, request) { resent, batch ->
            check(window === pending && !pending.future.isDone) { "Blocking interaction changed during reconnect" }
            pending.published = pending.published.copy(gameStateId = resent.gameStateId)
            pending.cut = pending.cut.copy(gameStateId = resent.gameStateId, messages = batch, transition = null)
            pending.restartDeadline()
        }
    }

    override fun terminalCutCandidateLocked(): PromptTerminalCutCandidate? =
        window
            ?.takeUnless { it.future.isDone }
            ?.cut
            ?.let { PromptTerminalCutCandidate(PromptTerminalPriority.Blocking, it) }

    fun submitOptional(
        interactionId: String,
        gameStateId: Int,
        accepted: Boolean,
    ): Boolean =
        synchronized(owner.feedLock) {
            val pending = matching(interactionId, gameStateId) ?: return false
            val optional = pending.published.interaction as? BlockingInteraction.Optional ?: return false
            optional.commanderReturn?.let { context ->
                val game = owner.bridge.getGame() ?: owner.fail(IllegalStateException("Game unavailable"))
                val prior = owner.bridge.projectionStateSnapshot()
                val planner = LogicalSequencePlanner(prior.sequence)
                val prepared =
                    try {
                        owner.feed(runtimeSeat).builder.commanderPromptCleanup(
                            game,
                            planner,
                            context,
                            owner.beforeCommanderCleanupMaterialization,
                        )
                    } catch (ex: Exception) {
                        owner.fail(ex)
                    }
                owner.cutInstaller.install(
                    owner.feed(runtimeSeat),
                    PreparedCut.prepare(
                        prior,
                        planner,
                        prepared.bundle.messages,
                        prepared.transition,
                        prepared.closesPlaybackFrame,
                    ),
                    CutInstallHooks(beforeInstall = owner.beforeCommanderCleanupInstall),
                ) { ex -> owner.fail(ex) }
            }
            pending.future.complete(Answer.Optional(accepted))
        }

    fun openingHandDefaultAction(): Action? =
        synchronized(owner.feedLock) {
            val pending = window?.takeUnless { it.future.isDone } ?: return null
            val interaction = pending.published.interaction as? BlockingInteraction.OpeningHandActions ?: return null
            pending.offeredOpeningHandActions().filterIndexed { index, _ -> interaction.offers[index].takenByDefault }.firstOrNull()
        }

    /**
     * Takes the opening-hand action [actions] names. The client answers with one offered action, and is asked again
     * about the rest, or with a pass that declines the rest. Any other answer takes the default so the game still
     * starts.
     */
    fun submitOpeningHandActions(
        interactionId: String,
        gameStateId: Int,
        actions: List<Action>,
    ): Boolean =
        synchronized(owner.feedLock) {
            val pending = matching(interactionId, gameStateId) ?: return false
            val interaction = pending.published.interaction as? BlockingInteraction.OpeningHandActions ?: return false
            val offered = pending.offeredOpeningHandActions()
            val action = actions.singleOrNull()
            val taken = offered.indexOfFirst { it.instanceId == action?.instanceId && it.abilityGrpId == action.abilityGrpId }
            val answer =
                when {
                    action?.actionType == ActionType.Pass -> OpeningHandAnswer(emptyList(), final = true)
                    action?.actionType == ActionType.OpeningHandAction && taken >= 0 ->
                        OpeningHandAnswer(listOf(taken), final = offered.size == 1)
                    else -> {
                        log.warn("Unexpected opening-hand actions answer {}; taking the default", actions.map { it.actionType })
                        interaction.defaultAnswer
                    }
                }
            pending.future.complete(Answer.OpeningHand(answer))
        }

    private fun Window.offeredOpeningHandActions(): List<Action> =
        cut.messages
            .single { it.hasActionsAvailableReq() }
            .actionsAvailableReq.actionsList
            .filter { it.actionType == ActionType.OpeningHandAction }

    fun submitCardName(
        interactionId: String,
        gameStateId: Int,
        value: String,
    ): Boolean =
        synchronized(owner.feedLock) {
            val pending = matching(interactionId, gameStateId) ?: return false
            if (pending.published.interaction !is BlockingInteraction.CardName) return false
            pending.future.complete(Answer.CardName(value))
        }

    fun submitNumeric(
        interactionId: String,
        gameStateId: Int,
        value: Int,
    ): Boolean =
        synchronized(owner.feedLock) {
            val pending = matching(interactionId, gameStateId) ?: return false
            val numeric = pending.published.interaction as? BlockingInteraction.Numeric ?: return false
            if (value !in numeric.min..numeric.max) return false
            pending.future.complete(Answer.Numeric(value))
        }

    fun submitDamageCommand(
        interactionId: String,
        gameStateId: Int,
        commands: List<DamageAssignmentCommand>,
    ): Boolean =
        synchronized(owner.feedLock) {
            val pending = matching(interactionId, gameStateId) ?: return false
            if (pending.damageAssigners.isEmpty()) return false
            if (commands.map { it.attackerInstanceId } != pending.damageAssigners.map { it.attackerInstanceId }) return false
            val damage = pending.published.interaction as? BlockingInteraction.Damage
            val assignments =
                commands.zip(pending.damageAssigners).map { (command, published) ->
                    if (command.totalDamage != 0 && command.totalDamage != published.totalDamage) return false
                    if (command.assignments.map { it.targetInstanceId } != published.slots.map { it.instanceId }) return false
                    val amounts = command.assignments.map { it.assignedDamage }
                    if (amounts.any { it < 0 }) return false
                    // With no blockers left, declining to assign as though unblocked assigns no damage
                    // (with trample, Forge still deals all of it to the attacked slot).
                    val noBlockers = damage?.canIgnoreBlockers == true && damage.blockerIds.isEmpty()
                    val sum = amounts.sumOf(Int::toLong)
                    if (sum != published.totalDamage.toLong() && !(noBlockers && sum == 0L)) return false
                    if (published.slots.zip(amounts).any { (slot, amount) -> slot.maxDamage > 0 && amount > slot.maxDamage }) {
                        return false
                    }
                    val assigned = published.slots.zip(amounts)
                    val blockerIds = damage?.blockerIds.orEmpty()
                    val (toBlockers, toDefender) = assigned.partition { (slot, _) -> slot.targetId != null && slot.targetId in blockerIds }
                    val defenderDamage = toDefender.sumOf { it.second }
                    // As though unblocked, all of it goes to the defender. Otherwise creature recipients have no
                    // damage order, and defender damage needs trample and lethal on every blocker.
                    val ignoresBlockers = damage?.canIgnoreBlockers == true && defenderDamage == published.totalDamage
                    if (!ignoresBlockers &&
                        defenderDamage > 0 &&
                        (
                            damage?.canIgnoreBlockers == true &&
                                !damage.hasTrample ||
                                toBlockers.any { (slot, amount) -> amount < slot.minDamage }
                        )
                    ) {
                        return false
                    }
                    DamageAssignmentValue(
                        published.attackerId,
                        published.slots.zip(amounts).associateTo(linkedMapOf()) { (slot, amount) -> slot.targetId to amount },
                    )
                }
            val feed = owner.feed(runtimeSeat)
            val prior = owner.bridge.projectionStateSnapshot()
            val planner = LogicalSequencePlanner(prior.sequence)
            val confirmation = feed.builder.damageAssignmentConfirmation(planner).messages
            owner.cutInstaller.install(
                feed,
                PreparedCut.prepare(prior, planner, confirmation, projection = null, closesPlaybackFrame = false),
                onFailure = owner::fail,
            )
            pending.future.complete(Answer.Damage(assignments))
        }

    /**
     * Sends the open damage request again under a fresh msgId after its answer was refused.
     * The window stays pending with the same game state; only the re-sent msgId correlates.
     * Returns false when no damage request is open for [interactionId] and [gameStateId].
     */
    fun resendDamage(
        interactionId: String,
        gameStateId: Int,
    ): Boolean =
        synchronized(owner.feedLock) {
            val pending = matching(interactionId, gameStateId) ?: return false
            if (pending.damageAssigners.isEmpty()) return false
            val prior = owner.bridge.projectionStateSnapshot()
            val planner = LogicalSequencePlanner(prior.sequence)
            val resent =
                pending.cut.messages
                    .single { it.hasAssignDamageReq() }
                    .toBuilder()
                    .setMsgId(planner.nextMsgId())
                    .build()
            owner.cutInstaller.install(
                owner.feed(runtimeSeat),
                PreparedCut.prepare(prior, planner, listOf(resent), projection = null, closesPlaybackFrame = false),
            ) { ex -> owner.fail(ex, pending.cut) }
            pending.cut = pending.cut.copy(messages = pending.cut.messages.map { if (it.hasAssignDamageReq()) resent else it })
            pending.restartDeadline()
            true
        }

    override fun terminate(cause: Throwable) {
        synchronized(owner.feedLock) {
            window?.future?.completeExceptionally(cause)
            window = null
            damageCache.clear()
        }
    }

    override fun reset() {
        synchronized(owner.feedLock) {
            window = null
            damageCache.clear()
        }
    }

    @Suppress("LongMethod", "CanBeNonNullable") // One lock-scoped publication owns blocking-window metadata and installation.
    private fun publish(
        interaction: BlockingInteraction,
        damageCards: Map<ForgeCardId, Card> = emptyMap(),
        sourceCard: Card? = null,
        build: (MatchCutCoordinator.ViewerFeed, Game, LogicalSequencePlanner) -> BlockingInteractionMaterializer.Prepared,
    ): Window {
        owner.beforePublicationLock?.invoke()
        val pending =
            synchronized(owner.feedLock) {
                owner.ensureOpen()
                check(window == null) { "A blocking interaction is already pending" }
                val feed = owner.feed(runtimeSeat)
                val game = owner.bridge.getGame() ?: owner.fail(IllegalStateException("Game unavailable"))
                val prior = owner.bridge.projectionStateSnapshot()
                val planner = LogicalSequencePlanner(prior.sequence)
                var viewerPrepared: BundleBuilder.PreparedViewerCut<BlockingInteractionMaterializer.Prepared>? = null
                val prepared =
                    try {
                        viewerPrepared =
                            (interaction as? BlockingInteraction.CardName)?.let {
                                feed.builder.cardNameWithReveal(game, planner, it, owner.viewerRoutes(runtimeSeat))
                            } ?: (interaction as? BlockingInteraction.Optional)
                                ?.takeIf {
                                    it.commanderReturn != null ||
                                        it.forceSnapshotBeforePrompt ||
                                        it.etbPayLifeReplacement
                                }?.let { optional ->
                                    feed.builder.optionalInteractionBundle(
                                        game,
                                        planner,
                                        optional,
                                        owner.viewerRoutes(runtimeSeat),
                                        sourceCard,
                                    )
                                }
                        (viewerPrepared?.player ?: build(feed, game, planner)).also { afterMaterialization?.invoke() }
                    } catch (ex: Exception) {
                        owner.fail(ex)
                    }
                val published =
                    PublishedBlockingInteraction(
                        UUID.randomUUID().toString(),
                        checkNotNull(prepared.bundle.actionGameStateId),
                        interaction,
                    )
                val exact =
                    PendingPromptCut(
                        published.interactionId,
                        published.gameStateId,
                        interaction,
                        prepared.bundle.messages,
                        prepared.transition,
                    )
                val projection = prepared.transition?.nextState ?: prior
                val objectKeys = projection.identities.instanceIdToKey
                val damageAssigners =
                    prepared.bundle.messages
                        .asSequence()
                        .filter { it.hasAssignDamageReq() }
                        .flatMap { it.assignDamageReq.damageAssignersList.asSequence() }
                        .map { assigner ->
                            PublishedDamageAssigner(
                                assigner.instanceId,
                                checkNotNull(
                                    objectKeys[InstanceId(assigner.instanceId)] as? ForgeCardId,
                                ) { "Damage attacker was not published" },
                                assigner.totalDamage,
                                assigner.assignmentsList.map { slot ->
                                    PublishedDamageSlot(
                                        slot.instanceId,
                                        slot.minDamage,
                                        slot.maxDamage,
                                        // A player slot; the asker's own seat when a blocker divides as it chooses.
                                        if (owner.bridge.seatIds.any { it.value == slot.instanceId }) {
                                            null
                                        } else {
                                            checkNotNull(
                                                objectKeys[InstanceId(slot.instanceId)] as? ForgeCardId,
                                            ) { "Damage recipient was not published" }
                                        },
                                    )
                                },
                            )
                        }.toList()
                val created =
                    Window(
                        published,
                        exact,
                        CompletableFuture(),
                        damageCards,
                        damageAssigners,
                    )
                val cut =
                    if (viewerPrepared == null) {
                        PreparedCut.prepare(
                            prior,
                            planner,
                            prepared.bundle.messages,
                            prepared.transition,
                            prepared.closesPlaybackFrame,
                        )
                    } else {
                        PreparedCut.prepareForViewers(
                            prior,
                            planner,
                            viewerPrepared.viewers.map { PreparedViewerOutput(it.seatId, it.batches) },
                            viewerPrepared.transition,
                            viewerPrepared.closesPlaybackFrame,
                            playbackOwnerSeatId = runtimeSeat.takeIf { viewerPrepared.closesPlaybackFrame },
                        )
                    }
                if (viewerPrepared == null) {
                    owner.cutInstaller.install(
                        feed,
                        cut,
                        CutInstallHooks(beforeInstall = beforeInstall),
                    ) { ex -> owner.fail(ex, exact) }
                } else {
                    owner.cutInstaller.install(
                        cut,
                        CutInstallHooks(beforeInstall = beforeInstall),
                    ) { ex -> owner.fail(ex, exact) }
                }
                window = created
                created
            }
        owner.bridge.prioritySignal.signal()
        return pending
    }

    /** Waits for [pending]'s answer until the player leaves the game; a null [timeoutMs] has no other deadline. */
    private fun await(
        pending: Window,
        timeoutMs: Long?,
    ): Answer {
        synchronized(owner.feedLock) {
            pending.timeoutMs = timeoutMs
            pending.restartDeadline()
        }
        while (true) {
            val answer =
                try {
                    departure.await(pending.future, timeoutMs?.let { pending.remainingMs() })
                } catch (timeout: TimeoutException) {
                    beforeTimeoutClaim?.invoke()
                    claimTimeout(pending, timeout)
                } catch (ex: ExecutionException) {
                    throw ex.cause ?: ex
                }
            if (answer != null) return answer
        }
    }

    /** Fails [pending] with [timeout] unless it was answered or its deadline moved; null means wait again. */
    private fun claimTimeout(
        pending: Window,
        timeout: TimeoutException,
    ): Answer? =
        synchronized(owner.feedLock) {
            if (!pending.future.isDone && !departure.left && pending.remainingMs() > 0) return null
            if (pending.future.completeExceptionally(timeout)) {
                if (window === pending) window = null
                damageCache.clear()
                throw timeout
            }
            owner.ensureOpen()
            try {
                checkNotNull(pending.future.getNow(null)) { "Completed interaction has no answer" }
            } catch (ex: java.util.concurrent.CompletionException) {
                throw ex.cause ?: ex
            }
        }

    private fun clear(pending: Window) {
        synchronized(owner.feedLock) {
            if (window === pending) window = null
        }
    }

    private fun matching(
        interactionId: String,
        gameStateId: Int,
    ): Window? {
        val pending = window ?: return null
        if (pending.future.isDone) return null
        if (pending.published.interactionId != interactionId || pending.published.gameStateId != gameStateId) {
            return null
        }
        return pending
    }

    private fun resolveDamageMap(
        cards: Map<ForgeCardId, Card>,
        assignments: Map<ForgeCardId?, Int>,
    ): MutableMap<Card?, Int> = assignments.entries.associateTo(linkedMapOf()) { (id, amount) -> id?.let(cards::get) to amount }
}

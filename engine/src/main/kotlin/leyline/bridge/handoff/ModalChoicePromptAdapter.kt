package leyline.bridge.handoff

import forge.game.card.Card
import forge.game.spellability.AbilitySub
import forge.game.spellability.SpellAbility
import leyline.bridge.NonInteractiveScope
import leyline.bridge.types.AskingAbility
import leyline.bridge.types.PrioritySignal
import java.util.concurrent.TimeUnit

/**
 * Thin engine/session handoff for exact-handle modal requests.
 *
 * A choice whose options the client card data does not identify as modes, such as a
 * repeated [forge.game.ability.ApiType.GenericChoice], cannot be built as a modal
 * request; it is asked through [labelRuntime] as a named label choice over the option
 * labels instead.
 */
internal class ModalChoicePromptAdapter(
    private val timeout: () -> Long?,
    private val strict: Boolean,
    private val isGameLoopThread: () -> Boolean,
    private val runtime: () -> ModalChoiceInteractionRuntime?,
    private val prioritySignal: PrioritySignal?,
    private val record: (PromptRequest, PromptCallStatus, List<Int>) -> Unit,
    private val labelRuntime: () -> StaticChoiceInteractionRuntime?,
) {
    private val timeoutMs: Long? get() = timeout()

    fun request(
        request: PromptRequest,
        possible: List<AbilitySub>,
        sourceCard: Card,
        sourceAbility: SpellAbility,
    ): List<AbilitySub> {
        resolvePromptPolicyDefault(request) { indices ->
            record(request, PromptCallStatus.DEFAULTED_POLICY, indices)
            prioritySignal?.markPromptResolved()
        }?.let { indices -> return withinBudget(indices.mapNotNull(possible::getOrNull), sourceAbility) }
        val fallback =
            if (request.route.semantic == PromptSemantic.VoteChoice && request.min == 0) emptyList() else listOf(request.defaultIndex)
        val scope = NonInteractiveScope.active
        if (scope != null && strict) {
            refuseStrictPrompt(
                "[strict] Prompt [${request.promptType}] \"${request.message}\" requested inside non-interactive scope $scope",
            )
        }
        if (!isGameLoopThread() && strict) {
            refuseStrictPrompt(
                "[strict] Prompt [${request.promptType}] \"${request.message}\" requested " +
                    "from non-game thread ${Thread.currentThread().name}",
            )
        }
        if (scope != null) {
            record(request, PromptCallStatus.NON_INTERACTIVE_SCOPE, fallback)
            return fallback.mapNotNull(possible::getOrNull)
        }
        if (!isGameLoopThread()) {
            record(request, PromptCallStatus.NON_GAME_THREAD, fallback)
            return fallback.mapNotNull(possible::getOrNull)
        }
        if (timeoutMs == 0L) {
            return fallback.mapNotNull(possible::getOrNull)
        }
        val modalRuntime = checkNotNull(runtime()) { "ModalChoice runtime is not registered" }
        val result =
            try {
                if (modalRuntime.identifiesModes(possible, sourceCard, sourceAbility)) {
                    modalRuntime.awaitSelection(request, possible, sourceCard, sourceAbility, timeoutMs)
                } else {
                    null
                }
            } catch (ex: Exception) {
                record(request, PromptCallStatus.ERROR, emptyList())
                throw ex
            }
        if (result == null) {
            val weights = possible.map(ModeBudget::weight)
            return withinBudget(
                requestByLabel(request, fallback, sourceAbility, modalRuntime, weights).mapNotNull(possible::getOrNull),
                sourceAbility,
            ).also { chosen ->
                val asking = request.askingAbility
                // Forge drops a trigger put on the stack without a mode.
                if (chosen.isEmpty() && asking is AskingAbility.BeingPutOnStack) labelRuntime()?.retireUnchosen(asking)
            }
        }
        record(
            request,
            if (result.timedOut) PromptCallStatus.TIMEOUT else PromptCallStatus.RESPONDED,
            result.optionIndices,
        )
        if (result.timedOut) prioritySignal?.signal() else prioritySignal?.markPromptResolved()
        if (result.cancelled) throw ModalCastCancelledException()
        return result.handles
    }

    /** The longest prefix of [chosen] that fits [sourceAbility]'s budget. */
    private fun withinBudget(
        chosen: List<AbilitySub>,
        sourceAbility: SpellAbility,
    ): List<AbilitySub> {
        val budget = ModeBudget.of(sourceAbility) ?: return chosen
        var spent = 0
        return chosen.takeWhile { mode -> (spent + ModeBudget.weight(mode) <= budget).also { if (it) spent += ModeBudget.weight(mode) } }
    }

    /**
     * Asks [request] by label. A repeatable choice is asked one pick at a time, each pick
     * required until [PromptRequest.min] picks are made and optional up to
     * [PromptRequest.max], all within one deadline; once it passes, the remaining required
     * picks take the fallback without asking. A weighted choice offers each pick only the
     * modes whose [weights] still fit its budget, and stops when none does. Only a cast-time
     * choice by the player who activated it may be cancelled, as on the modal route.
     */
    private fun requestByLabel(
        request: PromptRequest,
        fallback: List<Int>,
        sourceAbility: SpellAbility,
        modalRuntime: ModalChoiceInteractionRuntime,
        weights: List<Int>,
    ): List<Int> {
        val cancellable = modalRuntime.mayCancel(request.route.semantic, sourceAbility)
        if (!request.allowRepeat || request.max <= 1) {
            return askByLabel(request.asNamedChoice(request.min, request.max, cancellable), fallback, timeoutMs) ?: fallback
        }
        val deadline = timeoutMs?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) }
        val budget = ModeBudget.of(sourceAbility)
        val picks = mutableListOf<Int>()
        while (picks.size < request.max) {
            val fitting = request.options.indices.filter { budget == null || picks.sumOf(weights::get) + weights[it] <= budget }
            if (fitting.isEmpty()) break
            val required = if (picks.size < request.min) 1 else 0
            val remainingMs = deadline?.let { TimeUnit.NANOSECONDS.toMillis(it - System.nanoTime()) }
            val defaults = fallback.firstOrNull()?.let { index -> List((request.min - picks.size).coerceAtLeast(0)) { index } }.orEmpty()
            val pick =
                if (remainingMs != null && remainingMs <= 0) {
                    record(request, PromptCallStatus.TIMEOUT, defaults)
                    prioritySignal?.signal()
                    null
                } else {
                    val shown = request.copy(options = fitting.map(request.options::get), defaultIndex = 0)
                    askByLabel(shown.asNamedChoice(required, 1, cancellable), defaults, remainingMs)?.map(fitting::get)
                }
            if (pick == null) {
                picks += defaults
                break
            }
            if (pick.isEmpty()) break
            picks += pick
        }
        return picks
    }

    /**
     * Asks one label choice within [waitMs]. A timeout is recorded with [timeoutAnswer] and
     * returns null; a cancellation unwinds the cast.
     */
    private fun askByLabel(
        request: PromptRequest,
        timeoutAnswer: List<Int>,
        waitMs: Long?,
    ): List<Int>? {
        val labels = checkNotNull(labelRuntime()) { "StaticChoice runtime is not registered" }
        return try {
            labels.awaitSelection(request, waitMs).also {
                record(request, PromptCallStatus.RESPONDED, it)
                prioritySignal?.markPromptResolved()
            }
        } catch (_: StaticChoiceInteractionTimeoutException) {
            record(request, PromptCallStatus.TIMEOUT, timeoutAnswer)
            prioritySignal?.signal()
            null
        } catch (_: StaticChoiceCancelledException) {
            record(request, PromptCallStatus.RESPONDED, emptyList())
            prioritySignal?.markPromptResolved()
            throw ModalCastCancelledException()
        } catch (ex: Exception) {
            record(request, PromptCallStatus.ERROR, emptyList())
            throw ex
        }
    }

    private fun PromptRequest.asNamedChoice(
        min: Int,
        max: Int,
        cancellable: Boolean,
    ): PromptRequest {
        val cappedMin = min.coerceIn(0, options.size)
        return copy(
            min = cappedMin,
            max = max.coerceIn(maxOf(cappedMin, 1), options.size),
            allowRepeat = false,
            defaultIndex = defaultIndex.coerceIn(options.indices),
            route = PromptRouteResolver.resolve(PromptSemantic.NamedChoice),
            staticList = null,
            staticOptionIds = options.indices.map { it + 1 },
            allowCancel = cancellable,
        )
    }
}

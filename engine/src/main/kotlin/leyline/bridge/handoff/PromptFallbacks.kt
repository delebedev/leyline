package leyline.bridge.handoff

import forge.game.card.Card
import leyline.bridge.NonInteractiveScope
import leyline.bridge.types.ForgeCardId

/** Value adapters used only when a match-scoped runtime is intentionally inactive. */
internal fun fallbackOrder(
    indices: List<Int>,
    candidateHandles: List<Card>,
): OrderInteractionResult {
    val ordered = (indices.filter(candidateHandles.indices::contains) + candidateHandles.indices).distinct()
    return OrderInteractionResult(ordered, ordered.map(candidateHandles::get))
}

internal fun fallbackGrouping(
    request: PromptRequest,
    selectedIndices: List<Int>,
    candidateHandles: List<Card>,
): GroupingInteractionResult {
    val awayIndices =
        if (candidateHandles.size == 1 && request.options.size == 2) {
            if (selectedIndices.firstOrNull() == 1) listOf(0) else emptyList()
        } else {
            selectedIndices.filter(candidateHandles.indices::contains).distinct()
        }
    return GroupingInteractionResult(
        interactionId = "",
        context = (request.route as ResolvedPromptRoute.Grouping).context,
        topHandles = candidateHandles.filterIndexed { index, _ -> index !in awayIndices },
        awayHandles = candidateHandles.filterIndexed { index, _ -> index in awayIndices },
        timedOut = false,
    )
}

internal fun fallbackCardSelect(
    request: PromptRequest,
    candidateHandles: List<Card>,
): CardSelectInteractionResult {
    check(request.min in 0..request.max && request.min <= candidateHandles.size) { "Invalid CardSelect cardinality" }
    val preferred = listOf(request.defaultIndex).filter(candidateHandles.indices::contains)
    val selected = (preferred + candidateHandles.indices).distinct().take(request.min)
    return CardSelectInteractionResult(selected, selected.map(candidateHandles::get))
}

internal fun fallbackRevealChoice(
    indices: List<Int>,
    request: PromptRequest,
    candidateHandles: List<Card>,
    revealEntry: PromptJournal.RevealEntry,
    recordExiledUnderSource: Boolean,
    journal: PromptJournal,
): RevealChoiceInteractionResult {
    val selected = indices.filter(candidateHandles.indices::contains).distinct()
    if (recordExiledUnderSource) {
        request.sourceEntityId?.let(::ForgeCardId)?.let { source ->
            selected.forEach { index ->
                journal.record(PromptSideEffect.ExiledUnderSource(ForgeCardId(candidateHandles[index].id), source))
            }
        }
    }
    journal.clearActiveReveal(revealEntry)
    return RevealChoiceInteractionResult(selected, selected.map(candidateHandles::get), timedOut = false)
}

internal fun fallbackOneShot(
    indices: List<Int>,
    candidateHandles: List<Card>,
): OneShotPayCostsResult =
    OneShotPayCostsResult(
        indices,
        indices.mapNotNull(candidateHandles::getOrNull),
    )

/** The first-fit GatherCounters payment, recorded under [status] as the answer to its [fallbackRequest]. */
internal fun GatherCountersWindowInput.recordedFallback(
    candidateHandles: List<Card>,
    status: PromptCallStatus,
    record: (PromptRequest, PromptCallStatus, List<Int>) -> Unit,
): GatherCountersResult =
    firstFitResult(candidateHandles).also { result ->
        record(fallbackRequest(), status, result.payments.map { candidateHandles.indexOf(it.handle) })
    }

/** The request a GatherCounters payment stands for in the prompt history: answered without a player, or asked with a gap. */
internal fun GatherCountersWindowInput.fallbackRequest(): PromptRequest =
    PromptRequest(
        promptType = "gatherCounters",
        message = "Remove $amountToGather $counterType counters",
        options = sources.map { "${it.forgeCardId.value}:${it.maxAmount}" },
        min = 0,
        max = sources.size,
    )

/**
 * How a prompt that reaches no player is answered. With [noRuntime] it can only be
 * a default. Otherwise an active non-interactive scope comes first, so a probe
 * inside a scope is told apart from a zero-timeout bridge's default, then a zero
 * timeout, then a prompt raised off the game thread.
 */
internal fun unpublishedStatus(
    timeoutMs: Long?,
    noRuntime: Boolean = false,
): PromptCallStatus =
    when {
        noRuntime -> PromptCallStatus.DEFAULTED_POLICY
        NonInteractiveScope.active != null -> PromptCallStatus.NON_INTERACTIVE_SCOPE
        timeoutMs == 0L -> PromptCallStatus.DEFAULTED_POLICY
        else -> PromptCallStatus.NON_GAME_THREAD
    }

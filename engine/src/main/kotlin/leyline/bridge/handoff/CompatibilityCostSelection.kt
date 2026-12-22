package leyline.bridge.handoff

import forge.game.GameEntity
import forge.game.spellability.SpellAbility

/** Exact SelectTargets-compatible entity choice owned by the match cut. */
interface CompatibilityCostSelectionRuntime {
    /** Asks [request] for [ability], the one being paid for or resolved. */
    fun awaitSelection(
        request: PromptRequest,
        candidateHandles: List<GameEntity>,
        ability: SpellAbility?,
        timeoutMs: Long?,
    ): CompatibilityCostSelectionResult
}

data class CompatibilityCostSelectionResult(
    val optionIndices: List<Int>,
    val handles: List<GameEntity>,
    val timedOut: Boolean = false,
)

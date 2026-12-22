package leyline.bridge.coord

import forge.game.GameEntity
import forge.game.spellability.SpellAbility
import leyline.bridge.handoff.CompatibilityCostSelectionResult
import leyline.bridge.handoff.CompatibilityCostSelectionRuntime
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.types.SeatId

/** Match-scoped SelectTargets compatibility owner for entity choices. */
internal class MatchCompatibilityCostSelectionRuntime(
    private val owner: MatchCutCoordinator,
    private val runtimeSeat: SeatId,
) : CompatibilityCostSelectionRuntime {
    private val targeting: MatchTargetingInteractionRuntime get() = owner.promptRuntimes(runtimeSeat).targeting

    override fun awaitSelection(
        request: PromptRequest,
        candidateHandles: List<GameEntity>,
        ability: SpellAbility?,
        timeoutMs: Long?,
    ): CompatibilityCostSelectionResult {
        val indices = targeting.awaitCompatibility(request, candidateHandles, ability, timeoutMs)
        return CompatibilityCostSelectionResult(indices, indices.mapNotNull(candidateHandles::getOrNull))
    }
}

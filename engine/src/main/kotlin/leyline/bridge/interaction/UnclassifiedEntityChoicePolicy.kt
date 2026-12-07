package leyline.bridge.interaction

import leyline.DevCheck
import leyline.bridge.handoff.AutomaticAnswerRule
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.ResolvedPromptRoute

/**
 * Disposition for a resolution choice outside a typed card route, such as a mixed
 * creature-and-player domain or a domain holding section headers or hidden cards.
 *
 * Generic entity choices without a typed route or named rule share this policy.
 * The choice is asked over the options the chooser can be shown. Section headers are
 * not answers. Selectable options the chooser cannot be shown are [Disposition.hidden];
 * the caller counts them as a [leyline.bridge.handoff.PromptOptionGap.HiddenCandidates] gap.
 */
internal object UnclassifiedEntityChoicePolicy {
    sealed interface Disposition {
        /** Original indices of selectable options the chooser cannot be shown. */
        val hidden: List<Int>

        /** Original option indices to ask over. */
        data class Ask(
            val shown: List<Int>,
            override val hidden: List<Int> = emptyList(),
        ) : Disposition

        /**
         * Original option indices answered without asking. [rule] names why no choice
         * is lost; it is null when only [hidden] options left nothing to ask.
         */
        data class Automatic(
            val indices: List<Int>,
            val rule: AutomaticAnswerRule?,
            override val hidden: List<Int> = emptyList(),
        ) : Disposition
    }

    /**
     * @param showable per option, whether the chooser can be shown it
     * @param selectable per option, whether the engine accepts it as an answer;
     *   section headers are neither showable nor selectable
     */
    fun decide(
        request: PromptRequest,
        optional: Boolean,
        showable: List<Boolean>,
        selectable: List<Boolean>,
    ): Disposition? {
        if (!applies(request)) return null
        val unclassified = request.route is ResolvedPromptRoute.UnclassifiedEntityChoice
        require(showable.size == request.options.size && selectable.size == request.options.size) {
            "Every option needs a showable and selectable flag"
        }
        val legal = request.options.indices.filter { selectable[it] }
        val shown = legal.filter { showable[it] }
        val hidden = legal - shown.toSet()
        val required = if (optional) 0 else request.min.coerceAtLeast(1)
        // A rule names the answer only when the hidden options could not have changed it.
        val rule =
            when {
                legal.isEmpty() -> AutomaticAnswerRule.NoSelectableOption
                hidden.isNotEmpty() -> null
                legal.size == 1 -> AutomaticAnswerRule.SingleLegalOption
                else -> AutomaticAnswerRule.RequiredTakesAll
            }
        if (optional) return if (shown.isEmpty()) Disposition.Automatic(emptyList(), rule, hidden) else Disposition.Ask(shown, hidden)
        if (shown.size > required) return Disposition.Ask(shown, hidden)
        // Every shown option is required; the rest are hidden from the chooser.
        if (shown.isEmpty() && unclassified) {
            DevCheck.fail { "Mandatory resolution choice has no option the chooser can be shown" }
        }
        return Disposition.Automatic(shown + hidden.take(required - shown.size), rule, hidden)
    }

    /** Whether [request] is a choice this policy decides, rather than one with a typed route. */
    fun applies(request: PromptRequest): Boolean =
        request.route is ResolvedPromptRoute.UnclassifiedEntityChoice || isUnnamedGenericEntityChoice(request)

    /** A generic entity choice that no typed route or [leyline.bridge.handoff.AutomaticAnswerRule] covers. */
    private fun isUnnamedGenericEntityChoice(request: PromptRequest): Boolean {
        val route = request.route as? ResolvedPromptRoute.AutoResolve ?: return false
        return route.rule == null && request.candidateRefs.isEmpty() && request.targetingFinishOptionIndex == null
    }
}

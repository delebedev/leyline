package leyline.bridge.interaction

import forge.game.replacement.ReplacementEffect

/**
 * One controller's answer to a choice among optional replacements on the engine thread.
 * Forge asks for an effect even when the player declines all of them. It then confirms
 * each effect separately and offers the remaining effects again after each refusal.
 */
internal class OptionalReplacementRun {
    private sealed interface Answer

    private class Apply(
        val effect: ReplacementEffect,
    ) : Answer

    private class DeclineAll(
        effects: List<ReplacementEffect>,
    ) : Answer {
        // Forge removes the chosen effect from its list before asking for confirmation.
        private val offered = effects.toList()
        val remaining = effects.toMutableSet()

        // Forge clears the run flags when the chain unwinds, even if it ended early.
        fun isLive(): Boolean = offered.all { it in remaining || it.hasRun() }
    }

    private var answer: Answer? = null

    fun start(
        offered: List<ReplacementEffect>,
        chosen: ReplacementEffect?,
    ): ReplacementEffect {
        answer = if (chosen == null) DeclineAll(offered) else Apply(chosen)
        return chosen ?: offered.first()
    }

    /** A fresh choice supersedes any unconsumed answer. */
    fun resume(offered: List<ReplacementEffect>): ReplacementEffect? {
        val pending = answer
        if (pending is DeclineAll && pending.isLive() && pending.remaining.containsAll(offered)) {
            return offered.first()
        }
        answer = null
        return null
    }

    /** Null leaves an unrelated confirmation to the controller. */
    fun confirm(effect: ReplacementEffect): Boolean? {
        return when (val pending = answer) {
            is Apply -> {
                if (pending.effect != effect) return null
                answer = null
                true
            }
            is DeclineAll -> {
                if (!pending.isLive() || !pending.remaining.remove(effect)) return null
                if (pending.remaining.isEmpty()) answer = null
                false
            }
            null -> null
        }
    }
}

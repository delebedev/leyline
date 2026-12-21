package leyline.bridge.handoff

import forge.game.GameEntity
import forge.game.card.Card
import forge.game.card.CardCollectionView
import forge.game.keyword.Keyword
import leyline.bridge.types.ForgeCardId
import org.slf4j.LoggerFactory

/**
 * Publishes coordinator-owned damage assignment interactions for
 * [leyline.bridge.coord.PriorityLoopCoordinator.promptForCombatDamage].
 *
 * Threading: [await] runs on the Forge engine thread. It blocks until the
 * session submits value assignments through the match coordinator.
 */
class DamageAssignmentGate(
    private val actionBridge: GameActionBridge,
    private val interactionRuntime: BlockingInteractionRuntime,
    /** False when the host has no prompt failsafe: the prompt then waits for the player. */
    private val promptDeadlines: Boolean,
) {
    private val log = LoggerFactory.getLogger(DamageAssignmentGate::class.java)

    /**
     * Asks whether [attacker] assigns its combat damage as though it weren't blocked, as one damage
     * request that also carries the division among [blockers]. True when the answer puts all of the
     * damage on [defender]. Otherwise the answered division, or [forgeDivision] when nobody answered,
     * is cached for the division Forge asks next, so no second request follows. With no blockers
     * left nothing is cached: no assigns no damage, or with trample all of it to [defender] anyway.
     */
    fun awaitIgnoreBlockers(
        attacker: Card,
        blockers: CardCollectionView,
        damageDealt: Int,
        defender: GameEntity?,
        forgeDivision: () -> Map<Card?, Int>?,
    ): Boolean {
        log.info("confirmStaticApplication: asking {} (id={}) to assign as though unblocked", attacker.name, attacker.id)
        val answer =
            interactionRuntime.awaitDamage(
                damageInteraction(attacker, blockers, damageDealt, defender, canIgnoreBlockers = true),
                attacker = attacker,
                blockers = blockers,
                defender = defender,
                timeoutMs = timeoutMs(),
                fallback = { forgeDivision().takeUnless { blockers.isEmpty() }?.toMutableMap() },
            )
        val toDefender =
            answer
                .orEmpty()
                .filterKeys { it == null || it !in blockers }
                .values
                .sum()
        if (damageDealt > 0 && toDefender == damageDealt) return true
        if (answer != null && blockers.isNotEmpty()) interactionRuntime.cacheDamage(attacker, answer, defender)
        return false
    }

    /** A division cached for [attacker] by an earlier answer, or null. */
    fun takeCached(
        attacker: Card,
        blockers: CardCollectionView,
    ): MutableMap<Card?, Int>? = interactionRuntime.takeCachedDamage(attacker, blockers)

    fun await(
        attacker: Card,
        blockers: CardCollectionView,
        damageDealt: Int,
        defender: GameEntity?,
        dividesAsChosen: Boolean = false,
        fallback: () -> MutableMap<Card?, Int>?,
    ): MutableMap<Card?, Int>? {
        log.info(
            "assignCombatDamage: prompting for {} (id={}, damage={}, blockers={}, dividesAsChosen={})",
            attacker.name,
            attacker.id,
            damageDealt,
            blockers.size,
            dividesAsChosen,
        )

        return interactionRuntime.awaitDamage(
            damageInteraction(attacker, blockers, damageDealt, defender, canIgnoreBlockers = false, dividesAsChosen = dividesAsChosen),
            attacker = attacker,
            blockers = blockers,
            defender = defender,
            timeoutMs = timeoutMs(),
            fallback = fallback,
        )
    }

    private fun timeoutMs(): Long? =
        blockingPromptTimeout(promptDeadlines, actionBridge.getTimeoutMs(), GameActionBridge.DEFAULT_TIMEOUT_MS)

    private fun damageInteraction(
        attacker: Card,
        blockers: CardCollectionView,
        damageDealt: Int,
        defender: GameEntity?,
        canIgnoreBlockers: Boolean,
        dividesAsChosen: Boolean = false,
    ) = BlockingInteraction.Damage.of(
        attackerId = ForgeCardId(attacker.id),
        blockerIds = blockers.map { ForgeCardId(it.id) },
        damageDealt = damageDealt,
        hasDeathtouch = attacker.hasKeyword(Keyword.DEATHTOUCH),
        hasTrample = attacker.hasKeyword(Keyword.TRAMPLE),
        hasDefender = defender != null,
        canIgnoreBlockers = canIgnoreBlockers,
        defenderCardId = (defender as? Card)?.let { ForgeCardId(it.id) },
        dividesAsChosen = dividesAsChosen,
        defenderIsAsker = dividesAsChosen && defender == attacker.controller,
    )
}

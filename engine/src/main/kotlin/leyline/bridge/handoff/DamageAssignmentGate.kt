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

    /** The division a declined [awaitIgnoreBlockers] answered for an attacker; null when nobody answered. */
    private var declined: Pair<ForgeCardId, Map<Card?, Int>?>? = null

    /**
     * Asks whether [attacker] assigns its combat damage as though it weren't blocked, as one damage
     * request that also carries the division among [blockers]. True when the answer puts all of the
     * damage on [defender]. Otherwise the answered division, or Forge's own when nobody answered,
     * serves the following [await] for this attacker without asking again.
     */
    fun awaitIgnoreBlockers(
        attacker: Card,
        blockers: CardCollectionView,
        damageDealt: Int,
        defender: GameEntity?,
    ): Boolean {
        declined = null
        log.info("confirmStaticApplication: asking {} (id={}) to assign as though unblocked", attacker.name, attacker.id)
        val answer =
            interactionRuntime.awaitDamage(
                damageInteraction(attacker, blockers, damageDealt, defender, canIgnoreBlockers = true),
                attacker = attacker,
                blockers = blockers,
                defender = defender,
                timeoutMs = timeoutMs(),
                fallback = { null },
            )
        val toDefender = answer.orEmpty().filterKeys { it == null || it !in blockers }
        if (damageDealt > 0 && toDefender.values.sum() == damageDealt) return true
        declined = ForgeCardId(attacker.id) to answer?.filterKeys { it != null && it in blockers }?.plus(null to toDefender.values.sum())
        return false
    }

    /** The division a declined [awaitIgnoreBlockers] left for [attacker], or null when it left none. */
    fun takeDeclined(
        attacker: Card,
        blockers: CardCollectionView,
        fallback: () -> MutableMap<Card?, Int>?,
    ): MutableMap<Card?, Int>? {
        val division = (declined?.takeIf { it.first.value == attacker.id } ?: return null).second
        declined = null
        if (division == null || division.keys.any { it != null && it !in blockers }) return fallback()
        return division.filterNot { (card, amount) -> card == null && amount == 0 }.toMutableMap()
    }

    fun await(
        attacker: Card,
        blockers: CardCollectionView,
        damageDealt: Int,
        defender: GameEntity?,
        fallback: () -> MutableMap<Card?, Int>?,
    ): MutableMap<Card?, Int>? {
        interactionRuntime.takeCachedDamage(attacker, blockers)?.let { return it }

        log.info(
            "assignCombatDamage: prompting for {} (id={}, damage={}, blockers={})",
            attacker.name,
            attacker.id,
            damageDealt,
            blockers.size,
        )

        return interactionRuntime.awaitDamage(
            damageInteraction(attacker, blockers, damageDealt, defender, canIgnoreBlockers = false),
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
    ) = BlockingInteraction.Damage.of(
        attackerId = ForgeCardId(attacker.id),
        blockerIds = blockers.map { ForgeCardId(it.id) },
        damageDealt = damageDealt,
        hasDeathtouch = attacker.hasKeyword(Keyword.DEATHTOUCH),
        hasTrample = attacker.hasKeyword(Keyword.TRAMPLE),
        hasDefender = defender != null,
        canIgnoreBlockers = canIgnoreBlockers,
        defenderCardId = (defender as? Card)?.let { ForgeCardId(it.id) },
    )
}

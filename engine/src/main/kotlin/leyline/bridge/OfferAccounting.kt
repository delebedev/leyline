package leyline.bridge

import forge.game.player.Player
import forge.game.spellability.SpellAbility
import leyline.bridge.handoff.GameActionBridge.ActionOffer
import leyline.bridge.handoff.IndistinguishableOffer
import leyline.bridge.handoff.forgeAbility
import wotc.mtgo.gre.external.messaging.Messages.Action
import java.util.IdentityHashMap

/**
 * What one priority projection did with each of its [PriorityActionCandidates].
 *
 * Every candidate ends in exactly one [Outcome]: an active offer, an inactive
 * action, a suppression under a named [OfferSuppression], or [Outcome.Unaccounted].
 * The projection records inactive actions and suppressions as it emits them;
 * active offers come from the final offer list, after indistinguishable offers
 * are dropped. A candidate the projection never looked at and that Forge does
 * not let the player play now is suppressed as [OfferSuppression.NotPlayableNow].
 * Anything else is unaccounted, which [OfferDiff] reports as a gap.
 */
class OfferAccounting(
    /** The priority player, who would activate each candidate. */
    private val player: Player? = null,
) {
    sealed interface Outcome {
        data object Active : Outcome

        data object Inactive : Outcome

        data class Suppressed(
            val rule: OfferSuppression,
        ) : Outcome

        /** No offer, no inactive action and no named rule; [hint] says what the projection saw, when it saw anything. */
        data class Unaccounted(
            val hint: String? = null,
        ) : Outcome
    }

    private val active = IdentityHashMap<SpellAbility, Unit>()
    private val inactive = IdentityHashMap<SpellAbility, Unit>()
    private val inactiveCasts = mutableMapOf<Action, SpellAbility>()
    private val suppressed = IdentityHashMap<SpellAbility, OfferSuppression>()
    private val hints = IdentityHashMap<SpellAbility, String>()

    /** An offer whose command carries no ability, such as a land play. */
    fun active(sa: SpellAbility) {
        active[sa] = Unit
    }

    fun inactive(sa: SpellAbility) {
        inactive[sa] = Unit
    }

    /** Binds a Cast to its ability so the diagnostic can verify the actual published action. */
    internal fun inactiveCast(
        sa: SpellAbility,
        action: Action,
    ) {
        inactive(sa)
        inactiveCasts.putIfAbsent(action, sa)
    }

    fun suppress(
        sa: SpellAbility,
        rule: OfferSuppression,
    ) {
        suppressed.putIfAbsent(sa, rule)
    }

    /** The projection looked at [sa] and published nothing for it, for a reason no rule names. */
    fun unaccounted(
        sa: SpellAbility,
        hint: String,
    ) {
        hints.putIfAbsent(sa, hint)
    }

    /**
     * Resolves every candidate against the published [offers]. An offer dropped as indistinguishable is the
     * [OfferSuppression.SameAction] rule when it does what the kept offer does, and unaccounted otherwise.
     */
    internal fun result(
        candidates: PriorityActionCandidates?,
        offers: List<ActionOffer>,
        dropped: List<IndistinguishableOffer> = emptyList(),
    ): Result {
        val offered = IdentityHashMap<SpellAbility, Unit>()
        offers.forEach { offer -> offer.forgeAbility()?.let { offered[it] = Unit } }
        val droppedHints = IdentityHashMap<SpellAbility, Outcome>()
        for ((kept, offer) in dropped) {
            val ability = offer.forgeAbility() ?: continue
            droppedHints[ability] =
                if (kept.forgeAbility()?.offerShape() == ability.offerShape()) {
                    Outcome.Suppressed(OfferSuppression.SameAction)
                } else {
                    Outcome.Unaccounted("its action equals another offer's, which does something else")
                }
        }
        val seen = IdentityHashMap<SpellAbility, Unit>()
        val outcomes =
            candidates
                ?.all
                .orEmpty()
                .flatMap { it.abilities() }
                .filter { seen.put(it, Unit) == null }
                .map { sa ->
                    sa to
                        when {
                            sa in offered || sa in active -> Outcome.Active
                            sa in inactive -> Outcome.Inactive
                            sa in droppedHints -> droppedHints.getValue(sa)
                            sa in suppressed -> Outcome.Suppressed(suppressed.getValue(sa))
                            !playableNow(sa) -> Outcome.Suppressed(OfferSuppression.NotPlayableNow)
                            sa in hints -> Outcome.Unaccounted(hints[sa])
                            else -> Outcome.Unaccounted()
                        }
                }
        return Result(outcomes, inactiveCasts.toMap())
    }

    private fun playableNow(sa: SpellAbility): Boolean =
        try {
            NonInteractiveScope.bestEffort {
                player?.let { sa.activatingPlayer = it }
                sa.canActivate()
            }
        } catch (_: Exception) {
            true
        }

    /** Each candidate with its outcome, in candidate order. */
    class Result(
        val outcomes: List<Pair<SpellAbility, Outcome>>,
        internal val inactiveCasts: Map<Action, SpellAbility> = emptyMap(),
    ) {
        val suppressed: List<Pair<SpellAbility, OfferSuppression>>
            get() = outcomes.mapNotNull { (sa, outcome) -> (outcome as? Outcome.Suppressed)?.let { sa to it.rule } }

        val unaccounted: List<Pair<SpellAbility, Outcome.Unaccounted>>
            get() = outcomes.mapNotNull { (sa, outcome) -> (outcome as? Outcome.Unaccounted)?.let { sa to it } }

        companion object {
            val Empty = Result(emptyList())
        }
    }
}

private fun PriorityActionCandidates.CardCandidates.abilities(): List<SpellAbility> =
    casts + activations + manaAbilities + listOfNotNull(landAbility, mdfcLandAbility)

/**
 * Why a projection intentionally publishes no action for a candidate the player could see.
 */
enum class OfferSuppression(
    val reason: String,
) {
    NotPlayableNow("Forge's own restrictions reject the ability in this window, such as timing, zone or an activation limit"),
    SameAction("another offer of the window makes the same play through the same action"),
    MissingActivationIdentity("the client cannot address this activation separately from an earlier offer on the source"),
    DedicatedFacePayment("the dedicated face action has no reply selector for a second payment"),
    ParallelFacePermission("selecting between simultaneous permissions for the same dedicated face is unconfirmed"),
    AdditionalCostChoice(
        "the card's additional-cost options share one Cast; the player chooses the option after submitting it",
    ),
}

/** What a player can tell about an offered ability: its effect, cost, text and the keyword declaration it came from. */
internal fun SpellAbility.offerShape(): List<Any?> = listOf(api, payCosts?.toSimpleString(), description, keyword?.original)

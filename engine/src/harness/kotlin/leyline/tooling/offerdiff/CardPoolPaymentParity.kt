package leyline.tooling.offerdiff

import com.google.common.eventbus.Subscribe
import forge.ai.ComputerUtilMana
import forge.game.card.Card
import forge.game.event.GameEventManaAbilityActivated
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import leyline.bridge.ActionAvailability
import leyline.bridge.ActionManaCosts
import leyline.bridge.Affordability
import leyline.bridge.NonInteractiveScope
import leyline.bridge.handoff.forgeAbility
import leyline.bridge.types.InstanceId
import leyline.game.mapping.ActionMapper
import leyline.game.snapshot.GsmSnapshot
import leyline.tooling.headless.MatchFlowHarness

/**
 * Payment parity over the card pool: whether the offered `autoTapSolution` names the sources
 * the automatic payment taps.
 *
 * For each card-and-zone state, on each of [BASES], the priority actions are built as a window
 * publishes them. For every offer of the card with a mana cost, the sources its solution names
 * are compared with the sources the seat's controller taps when it pays the cost on the same
 * state, through the same `applyManaToCost` a cast's payment reaches. The cost paid is Forge's
 * adjusted cost worked out without choosing a reduction for real, so player-chosen reductions
 * (Convoke, Delve and the like) are not taken, and Emerge and Offering casts are skipped. The
 * board, mana pool and life are put back after each payment, so one game serves every play and base.
 */
internal class CardPoolPaymentParity(
    private val pool: CardPoolOfferDiff,
) {
    /** [breaksParity]: the offer does not state the payment made, which a strict run gates. */
    enum class Verdict(
        val breaksParity: Boolean = false,
    ) {
        /** The solution and the payment tap the same cards. */
        Agree,

        /** The solution taps the ability's own source, which the ability's {T} cost needs. */
        SelfTap(true),

        /** Both tap the same number of cards, not the same cards. */
        Differs(true),

        /** The solution taps more cards than the payment. */
        OfferTapsMore(true),

        /** The solution taps fewer cards than the payment. */
        OfferTapsFewer(true),

        /** No solution is offered and the payment pays: every active play with a mana cost the board pays carries one. */
        NoSolution(true),

        /** A solution is offered and the payment fails. */
        SolutionUnpaid(true),

        /** No solution is offered and the payment fails: nothing to compare. */
        NeitherPays,
    }

    /** One offered play on one base. */
    data class Row(
        val base: String,
        val play: String,
        val affordability: Affordability,
        val verdict: Verdict,
        val offered: List<String>,
        val tapped: List<String>,
        /** Cards the payment tapped that added no mana. */
        val dead: List<String>,
    )

    data class Result(
        val card: String,
        val zone: ZoneType,
        val rows: List<Row>,
        val error: String? = null,
        val notPlaceable: Boolean = false,
    )

    fun run(
        cards: List<String>,
        onResult: (Result) -> Unit = {},
    ): List<Result> {
        leyline.bridge.bootstrap.GameBootstrap
            .initializeCardDatabase(quiet = true)
        return cards.flatMap { card ->
            pool.zonesFor(card).map { zone -> state(card, zone).also(onResult) }
        }
    }

    private fun state(
        card: String,
        zone: ZoneType,
    ): Result =
        pool.inState(
            card,
            zone,
            offerDiff = false,
            extraBattlefield = FIXTURES,
            failed = { error -> Result(card, zone, emptyList(), error, notPlaceable = error == null) },
        ) { harness, player, placed ->
            val sources =
                player.getCardsIn(ZoneType.Battlefield).filter { it !== placed && !it.isTapped && it.manaAbilities.isNotEmpty() }
            val rows = mutableListOf<Row>()
            try {
                for ((base, untapped) in BASES) {
                    val left = untapped.toMutableMap()
                    for (source in sources) {
                        val count = left[source.name] ?: 0
                        if (count > 0) left[source.name] = count - 1
                        source.setTapped(untapped.isNotEmpty() && count == 0)
                    }
                    rows += compareBase(harness, player, placed, zone, base)
                }
            } finally {
                sources.forEach { it.setTapped(false) }
            }
            Result(card, zone, rows)
        }

    private fun compareBase(
        harness: MatchFlowHarness,
        player: Player,
        placed: Card,
        zone: ZoneType,
        base: String,
    ): List<Row> {
        val game = player.game
        val bridge = harness.bridge
        val offers =
            ActionMapper
                .buildProjectionFromSnapshot(1, GsmSnapshot.capture(game, bridge, "payment-parity", 0), bridge)
                .offers
        val names = { ids: List<Int> -> ids.map { id -> game.findById(id)?.name ?: "#$id" } }
        return offers.mapNotNull { offer ->
            val sa = offer.forgeAbility() ?: return@mapNotNull null
            if (sa.isManaAbility || sa.isLandAbility) return@mapNotNull null
            if (sa.hostCard.name != placed.name || sa.hostCard.zone?.zoneType != zone) return@mapNotNull null
            // A sacrifice that lowers the cost is the player's choice and paying it sacrifices for real; the solution leaves it out.
            if (sa.isEmerge || sa.isOffering) return@mapNotNull null
            val offered =
                offer.action
                    .takeIf { it.hasAutoTapSolution() }
                    ?.autoTapSolution
                    ?.autoTapActionsList
                    ?.mapNotNull { bridge.getForgeCardId(InstanceId(it.instanceId))?.value }
            val payment = pay(sa, player) ?: return@mapNotNull null
            val verdict = verdict(sa, offered, payment)
            Row(
                base,
                pool.describe(sa).take(PLAY_LENGTH),
                ActionAvailability.affordability(sa, player),
                verdict,
                names(offered.orEmpty()),
                names(payment.tapped),
                names(payment.dead),
            )
        }
    }

    private fun verdict(
        sa: SpellAbility,
        offered: List<Int>?,
        payment: Payment,
    ): Verdict =
        when {
            offered != null && sa.payCosts?.hasTapCost() == true && sa.hostCard.id in offered -> Verdict.SelfTap
            offered == null && !payment.paid -> Verdict.NeitherPays
            offered == null -> Verdict.NoSolution
            !payment.paid -> Verdict.SolutionUnpaid
            offered.sorted() == payment.tapped.sorted() -> Verdict.Agree
            offered.size > payment.tapped.size -> Verdict.OfferTapsMore
            offered.size < payment.tapped.size -> Verdict.OfferTapsFewer
            else -> Verdict.Differs
        }

    /** What one automatic payment did: whether it paid, the cards it tapped, and those that added no mana. */
    private data class Payment(
        val paid: Boolean,
        val tapped: List<Int>,
        val dead: List<Int>,
    )

    private class ManaProduced {
        val bySource = mutableMapOf<Int, String>()

        @Subscribe
        fun on(event: GameEventManaAbilityActivated) {
            bySource.merge(event.source().id, event.produced()) { a, b -> "$a $b".trim() }
        }
    }

    /**
     * Runs the automatic payment for [sa] on the board as it stands and puts the board back, or
     * returns null when the play needs no mana.
     */
    private fun pay(
        sa: SpellAbility,
        player: Player,
    ): Payment? {
        val game = player.game
        val battlefield = game.getCardsIn(ZoneType.Battlefield).toList()
        val wasTapped = battlefield.associateWith { it.isTapped }
        val life = player.life
        val produced = ManaProduced()
        val activatingPlayer = sa.activatingPlayer
        sa.setActivatingPlayer(player)
        game.subscribeToEvents(produced)
        // Forge pays a {T} cost before the mana, so the payment can't tap the ability's own source.
        val selfTap = sa.payCosts?.hasTapCost() == true && sa.hostCard in wasTapped
        if (selfTap) sa.hostCard.setTapped(true)
        try {
            val paid =
                ActionManaCosts.preservingPaymentProbeState(sa, player) {
                    NonInteractiveScope.bestEffort {
                        // Quiet: best effort would take the largest Convoke, Improvise or Delve reduction.
                        val cost = NonInteractiveScope.quiet { ComputerUtilMana.calculateManaCost(sa.payCosts, sa, player, true, 0, false) }
                        if (cost.isPaid) return@bestEffort null
                        player.controller.applyManaToCost(cost, sa, null, null, false)
                    }
                } ?: return null
            val tapped = battlefield.filter { it.isTapped && wasTapped[it] == false && !(selfTap && it === sa.hostCard) }.map { it.id }
            val dead = tapped.filter { produced.bySource[it].isNullOrBlank() }
            val after = game.getCardsIn(ZoneType.Battlefield).toSet()
            check(after == battlefield.toSet()) {
                "the payment changed the battlefield: -${battlefield.filterNot {
                    it in after
                }.map { it.name }} +${after.filterNot { it in battlefield }.map { it.name }}"
            }
            return Payment(paid, tapped, dead)
        } finally {
            game.unsubscribeFromEvents(produced)
            wasTapped.forEach { (card, tapped) -> card.setTapped(tapped) }
            player.manaPool.resetPool()
            sa.payingMana.clear()
            if (player.life != life) player.setLife(life, null)
            sa.setActivatingPlayer(activatingPlayer)
        }
    }

    companion object {
        private const val PLAY_LENGTH = 90

        /** Battlefield fixtures beside the card pool's lands: rocks, a filter, a mana creature and utility lands. */
        val FIXTURES =
            listOf(
                "Llanowar Elves",
                "Sol Ring",
                "Arcane Signet",
                "Orzhov Signet",
                "Ancient Tomb",
                "Terrain Generator",
                "Kessig Wolf Run",
                "Gilded Lotus",
            )

        /** Base name to the sources left untapped, counted by card name; empty leaves every source untapped. */
        val BASES: List<Pair<String, Map<String, Int>>> =
            listOf(
                "all" to emptyMap(),
                "basics" to mapOf("Plains" to 4, "Island" to 4, "Swamp" to 4, "Mountain" to 4, "Forest" to 4, "Wastes" to 2),
                "one-each" to mapOf("Plains" to 1, "Island" to 1, "Swamp" to 1, "Mountain" to 1, "Forest" to 1, "Wastes" to 1),
                "islands+rocks" to mapOf("Island" to 3, "Sol Ring" to 1, "Arcane Signet" to 1),
                "elves" to mapOf("Forest" to 1, "Mountain" to 1, "Island" to 1, "Llanowar Elves" to 1),
                "tomb" to mapOf("Mountain" to 1, "Forest" to 1, "Swamp" to 1, "Terrain Generator" to 1, "Ancient Tomb" to 1),
                "wolf-run" to mapOf("Forest" to 1, "Mountain" to 1, "Wastes" to 1, "Kessig Wolf Run" to 1),
                "lotus" to mapOf("Gilded Lotus" to 1, "Forest" to 1, "Island" to 1),
                "signet" to mapOf("Orzhov Signet" to 1, "Swamp" to 1, "Plains" to 1, "Mountain" to 1, "Island" to 1),
            )
    }
}

package leyline.tooling.offerdiff

import com.google.common.eventbus.Subscribe
import forge.ai.ComputerUtilMana
import forge.game.event.GameEventManaAbilityActivated
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import leyline.bridge.ActionManaCosts
import leyline.bridge.NonInteractiveScope

/** The seat's automatic mana payment for a play, run on the board as it stands and then undone. */
internal object AutomaticPayment {
    /** What one automatic payment did: whether it paid, the cards it tapped, and those that added no mana. */
    data class Payment(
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
     * returns null when the play needs no mana. With [takeReductions] the cost takes the largest
     * Convoke, Improvise, Delve, Emerge or Offering reduction the board allows, as the offer's
     * estimate does, without tapping, exiling or sacrificing for real; without it no reduction is taken.
     */
    fun pay(
        sa: SpellAbility,
        player: Player,
        takeReductions: Boolean,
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
                        val cost =
                            if (takeReductions) {
                                ComputerUtilMana.calculateManaCost(sa.payCosts, sa, player, true, 0, false)
                            } else {
                                NonInteractiveScope.quiet { ComputerUtilMana.calculateManaCost(sa.payCosts, sa, player, true, 0, false) }
                            }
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
}

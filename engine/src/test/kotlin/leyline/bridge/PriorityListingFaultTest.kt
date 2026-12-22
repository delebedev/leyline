package leyline.bridge

import forge.game.card.Card
import forge.game.cost.Cost
import forge.game.player.Player
import forge.game.spellability.AbilityActivated
import forge.game.spellability.Spell
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotBeEmpty
import leyline.ContainedFault
import leyline.FaultContainment
import leyline.game.bundle.AbilityExhaustionFactsCapture
import leyline.game.mapping.ActionMapper
import leyline.game.snapshot.SnapshotCapture
import leyline.testkit.BoardTest

/** One card's listing fault in the priority window (ADR 0023). */
class PriorityListingFaultTest :
    BoardTest({
        test("a card whose listing throws is left out of the window in a match and fails a test run") {
            lateinit var bears: Card
            lateinit var growth: Card
            lateinit var courser: Card
            val board =
                startWithBoard { _, human, _ ->
                    bears = addCard("Grizzly Bears", human, ZoneType.Hand)
                    growth = addCard("Giant Growth", human, ZoneType.Hand)
                    courser = addCard("Centaur Courser", human, ZoneType.Battlefield)
                }
            val faults = listOf(ListingFault(courser), CastFault(growth))
            courser.addSpellAbility(faults[0])
            growth.addSpellAbility(faults[1])
            faults.forEach { (it as ArmedFault).armed = true }
            val heard = mutableListOf<ContainedFault>()
            FaultContainment.reporter = { heard += it }
            FaultContainment.withPolicy(rethrow = false) {
                val candidates = PriorityActionCandidates.query(board.game, board.human)
                val snapshot = SnapshotCapture.run(board.game, board.bridge, "test", 0)
                AbilityExhaustionFactsCapture.capture(snapshot, board.bridge)
                ActionMapper.buildNaiveActionsFromSnapshot(1, snapshot, board.bridge)
                assertSoftly {
                    candidates.forCard(courser).activations.shouldBeEmpty()
                    candidates.forCard(growth).casts.shouldBeEmpty()
                    candidates.forCard(bears).casts.shouldNotBeEmpty()
                    // Courser's only ability is the faulting free one: listed, it would be legal
                    PriorityActionCandidates.hasLegalNonManaAction(board.game, board.human).shouldBeFalse()
                }
            }
            FaultContainment.reporter = null
            heard.map { it.card to it.listing }.shouldContainAll(
                "Centaur Courser" to "activated abilities",
                "Giant Growth" to "castable abilities",
            )
            assertSoftly {
                FaultContainment.rethrows.shouldBeTrue()
                shouldThrow<IllegalStateException> { PriorityActionCandidates.query(board.game, board.human) }
                shouldThrow<IllegalStateException> { PriorityActionCandidates.hasLegalNonManaAction(board.game, board.human) }
                shouldThrow<IllegalStateException> { SnapshotCapture.run(board.game, board.bridge, "test", 0) }
            }
        }
    })

private interface ArmedFault {
    var armed: Boolean
}

/** An activated ability whose listing throws once armed, standing in for a Forge fault on one card. */
private class ListingFault(
    card: Card,
) : AbilityActivated(card, Cost("0", true), null),
    ArmedFault {
    override var armed = false

    override fun setActivatingPlayer(player: Player?) {
        check(!armed || player == null) { "listing fault" }
        super.setActivatingPlayer(player)
    }

    override fun resolve() = Unit
}

/** The same fault on a spell, met while listing a hand card's casts. */
private class CastFault(
    card: Card,
) : Spell(card, Cost("0", true)),
    ArmedFault {
    override var armed = false

    override fun setActivatingPlayer(player: Player?) {
        check(!armed || player == null) { "listing fault" }
        super.setActivatingPlayer(player)
    }

    override fun resolve() = Unit
}

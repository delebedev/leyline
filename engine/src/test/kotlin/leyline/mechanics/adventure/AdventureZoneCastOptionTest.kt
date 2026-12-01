package leyline.mechanics.adventure

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.bridge.ActionAvailability
import leyline.bridge.PriorityActionCandidates
import leyline.game.mapping.ActionMapper
import leyline.game.snapshot.SnapshotCapture
import leyline.testkit.BoardTest
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

private const val PRINTED_PERMISSION =
    "Mode\$ Continuous | MayPlay\$ True | Affected\$ Card.IsRemembered | AffectedZone\$ Exile"
private const val GENERIC_PERMISSION =
    "Mode\$ Continuous | MayPlay\$ True | MayPlayAltManaCost\$ 3 | Affected\$ Card.IsRemembered | AffectedZone\$ Exile"

/**
 * An Adventure card under several cast permissions offers the payable one.
 * Forge's order between a card's permissions is unspecified, so each case
 * fixes the order of the Adventure options before projecting.
 */
class AdventureZoneCastOptionTest :
    BoardTest({
        for (unpayableFirst in listOf(true, false)) {
            test("a payable Adventure permission wins over an unpayable one, unpayable listed first: $unpayableFirst") {
                lateinit var exiled: forge.game.card.Card
                val board =
                    startWithBoard { _, human, _ ->
                        exiled = addCard("Bonecrusher Giant", human, ZoneType.Exile)
                        // The printed {1}{R} is unpayable with Islands; the generic {3} is payable.
                        repeat(3) { addCard("Island", human, ZoneType.Battlefield) }
                        for ((name, permission) in listOf("Ornithopter" to PRINTED_PERMISSION, "Memnite" to GENERIC_PERMISSION)) {
                            val source = addCard(name, human, ZoneType.Battlefield)
                            source.addRemembered(exiled)
                            source.addStaticAbility(permission)
                        }
                    }
                board.game.action.checkStaticAbilities()
                val queried = PriorityActionCandidates.query(board.game, board.human)
                val (unpayable, payable) =
                    queried.forCard(exiled).casts.partition {
                        it.isAdventure && !ActionAvailability.canExecute(it, board.human)
                    }
                val ordered = if (unpayableFirst) unpayable + payable else payable + unpayable
                val candidates =
                    PriorityActionCandidates(
                        queried.all.associate { c -> c.card.id to if (c.card === exiled) c.copy(casts = ordered) else c },
                    )
                val projection =
                    ActionMapper.buildProjectionFromSnapshot(
                        1,
                        SnapshotCapture.run(board.game, board.bridge, "test", 0),
                        board.bridge,
                        candidates,
                    )
                assertSoftly {
                    unpayable.shouldHaveSize(1)
                    payable.count { it.isAdventure } shouldBe 1
                    val offer = projection.actions.actionsList.filter { it.actionType == ActionType.CastAdventure }
                    offer.shouldHaveSize(1)
                    offer
                        .single()
                        .manaCostList
                        .filter { it.colorList.contains(ManaColor.Generic) }
                        .sumOf { it.count } shouldBe 3
                    projection.actions.inactiveActionsList
                        .count { it.actionType == ActionType.CastAdventure } shouldBe 0
                }
            }
        }
    })

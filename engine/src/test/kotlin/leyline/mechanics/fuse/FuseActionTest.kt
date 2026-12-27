package leyline.mechanics.fuse

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.testkit.BoardTest
import leyline.testkit.humanPlayer
import leyline.testkit.lostPlays
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/**
 * A split card with Fuse in hand (CR 702.102) is offered three ways: each half, carrying the half's grpId, and
 * both halves together, carrying the whole card's grpId and the two costs combined.
 *
 * Test card: Alive // Well — Alive {3}{G} creates a 3/3 Centaur, Well {W} gains 2 life per creature.
 */
class FuseActionTest :
    BoardTest({

        fun Action.costByColor() = manaCostList.associate { it.colorList.single() to it.count }

        for (target in listOf(true, false)) {
            test("Dead and Gone under Omniscience require a legal target for either cost (target present: $target)") {
                val board =
                    startWithBoard { _, human, ai ->
                        addCard("Omniscience", human)
                        repeat(3) { addCard("Mountain", human) }
                        if (target) addCard("Grizzly Bears", ai)
                        addCard("Dead // Gone", human, ZoneType.Hand)
                    }
                val iid = board.human.hand.iid("Dead // Gone")
                val casts = board.actions().actionsList.filter { it.actionType == ActionType.Cast && it.instanceId == iid }
                val costs = casts.map { board.bridge.cardRepository.findNameByGrpId(it.grpId) to it.manaCostList.sumOf { m -> m.count } }
                if (target) {
                    costs shouldContainExactlyInAnyOrder listOf("Dead" to 1, "Dead" to 0, "Gone" to 3, "Gone" to 0)
                } else {
                    costs.shouldBeEmpty()
                }
            }
        }

        test("a fused split card offers each half and the fused cast, and Forge's plays are all offered") {
            val board =
                startWithBoard { _, human, _ ->
                    listOf("Forest", "Plains", "Forest", "Forest", "Forest").forEach { addCard(it, human) }
                    addCard("Alive // Well", human, ZoneType.Hand)
                }
            val b = board.bridge
            val iid =
                board.game.humanPlayer.hand
                    .iid("Alive // Well")
            val casts = board.actions().actionsList.filter { it.actionType == ActionType.Cast && it.instanceId == iid }
            val fused = casts.single { b.cardRepository.findNameByGrpId(it.grpId) == "Alive // Well" }
            assertSoftly {
                casts.map { b.cardRepository.findNameByGrpId(it.grpId) } shouldContainExactlyInAnyOrder
                    listOf("Alive", "Well", "Alive // Well")
                fused.costByColor() shouldBe mapOf(ManaColor.Generic to 3, ManaColor.Green_afc9 to 1, ManaColor.White_afc9 to 1)
                board.offerDiff().lostPlays().shouldBeEmpty()
            }
        }

        test("the fused cast is inactive while only one half can be paid") {
            val board =
                startWithBoard { _, human, _ ->
                    listOf("Forest", "Plains").forEach { addCard(it, human) }
                    addCard("Alive // Well", human, ZoneType.Hand)
                }
            val iid =
                board.game.humanPlayer.hand
                    .iid("Alive // Well")
            val repo = board.bridge.cardRepository
            val actions = board.actions()

            fun castNames(list: List<Action>) =
                list.filter { it.actionType == ActionType.Cast && it.instanceId == iid }.map { repo.findNameByGrpId(it.grpId) }
            assertSoftly {
                castNames(actions.actionsList) shouldContainExactlyInAnyOrder listOf("Well")
                castNames(actions.inactiveActionsList) shouldContainExactlyInAnyOrder listOf("Alive", "Alive // Well")
                board.offerDiff().lostPlays().shouldBeEmpty()
            }
        }
    })

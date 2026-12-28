package leyline.game.mapping

import forge.game.ability.AbilityKey
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.copilot.SnapshotHydration
import leyline.game.data.BasicLandAbilities
import leyline.testkit.Board
import leyline.testkit.BoardTest
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.SubType

class LiveBasicLandManaTest :
    BoardTest({
        test("Yavimaya gives Plains and Evolving Wilds a Forest mana slot until it leaves") {
            val (board, before, forest) =
                beginEffect("Yavimaya, Cradle of Growth", "Plains", "Evolving Wilds", "Snow-Covered Island")
            val plains = board.human.battlefield.iid("Plains")
            val wilds = board.human.battlefield.iid("Evolving Wilds")
            val snowIsland = board.human.battlefield.iid("Snow-Covered Island")
            val affected = mapOf(plains to setOf(SubType.Plains, SubType.Forest), wilds to setOf(SubType.Forest))
            val full = board.fullState()
            assertSoftly {
                before.getValue(plains).manaRows() shouldBe listOf(1001)
                before.getValue(snowIsland).manaRows() shouldBe listOf(1002)
                for ((iid, subtypes) in affected) {
                    val diffObject = forest.getValue(iid)
                    val fullObject = full.gameObjectsList.single { it.instanceId == iid }
                    diffObject.subtypesList.toSet() shouldBe subtypes
                    fullObject.uniqueAbilitiesList shouldBe diffObject.uniqueAbilitiesList
                    diffObject.uniqueAbilitiesList.map { it.grpId } shouldBe
                        before.getValue(iid).uniqueAbilitiesList.map { it.grpId } + 1005
                }
            }

            val hydrated = SnapshotHydration.hydrateWithReport(full, 1, board.bridge.cardRepository)
            try {
                val rebuilt = checkNotNull(hydrated.bridge.getPlayer(SeatId(1)))
                assertSoftly {
                    for (name in listOf("Plains", "Evolving Wilds")) {
                        val land = rebuilt.battlefield.card(name)
                        land.type.hasSubtype("Forest") shouldBe true
                        land.manaAbilities.mapNotNull { BasicLandAbilities.byTypeDerivedManaAbility(land, it) } shouldContain 1005
                    }
                }
            } finally {
                hydrated.bridge.teardownResources()
            }

            val restored = endEffect(board, "Yavimaya, Cradle of Growth")
            assertSoftly {
                for (iid in affected.keys + snowIsland) {
                    restored.getValue(iid).subtypesList shouldBe before.getValue(iid).subtypesList
                    restored.getValue(iid).uniqueAbilitiesList shouldBe before.getValue(iid).uniqueAbilitiesList
                }
            }
        }

        test("Urborg adds a Swamp mana slot beside a Guildgate's own ability") {
            val source = "Urborg, Tomb of Yawgmoth"
            val (board, before, swamp) = beginEffect(source, "Boros Guildgate")
            val gate = board.human.battlefield.iid("Boros Guildgate")
            val printed = before.getValue(gate).uniqueAbilitiesList.map { it.grpId }
            val restored = endEffect(board, source).getValue(gate)
            assertSoftly {
                swamp.getValue(gate).subtypesList.toSet() shouldBe setOf(SubType.Gate, SubType.Swamp)
                swamp.getValue(gate).uniqueAbilitiesList.map { it.grpId } shouldBe printed + 1003
                restored.subtypesList shouldBe before.getValue(gate).subtypesList
                restored.uniqueAbilitiesList shouldBe before.getValue(gate).uniqueAbilitiesList
            }
        }

        test("Blood Moon replaces nonbasic land abilities with Mountain mana and restores them when it leaves") {
            val (board, before, mountain) = beginEffect("Blood Moon", "Breeding Pool", "Evolving Wilds", "Snow-Covered Island")
            val pool = board.human.battlefield.iid("Breeding Pool")
            val wilds = board.human.battlefield.iid("Evolving Wilds")
            val snowIsland = board.human.battlefield.iid("Snow-Covered Island")
            val active = board.fullState().gameObjectsList.associateBy { it.instanceId }
            val restored = endEffect(board, "Blood Moon")
            assertSoftly {
                for (iid in listOf(pool, wilds)) {
                    mountain.getValue(iid).subtypesList shouldBe listOf(SubType.Mountain)
                    mountain.getValue(iid).uniqueAbilitiesList.map { it.grpId } shouldBe listOf(1004)
                    active.getValue(iid).uniqueAbilitiesList shouldBe mountain.getValue(iid).uniqueAbilitiesList
                    restored.getValue(iid).subtypesList shouldBe before.getValue(iid).subtypesList
                    restored.getValue(iid).uniqueAbilitiesList shouldBe before.getValue(iid).uniqueAbilitiesList
                }
                active.getValue(snowIsland).uniqueAbilitiesList shouldBe before.getValue(snowIsland).uniqueAbilitiesList
            }
        }
    })

private fun BoardTest.beginEffect(
    source: String,
    vararg lands: String,
): Triple<Board, Map<Int, GameObjectInfo>, Map<Int, GameObjectInfo>> {
    val board =
        startWithBoard { _, human, _ ->
            for (land in lands) addCard(land, human)
            addCard(source, human, ZoneType.Hand)
        }
    val before = board.fullState().gameObjectsList.associateBy { it.instanceId }
    val added =
        board.snapshotDiff {
            board.game.action.moveToPlay(board.human.hand.card(source), null, AbilityKey.newMap())
            board.game.action.checkStaticAbilities(false)
        }
    return Triple(board, before, added.gameObjectsList.associateBy { it.instanceId })
}

private fun BoardTest.endEffect(
    board: Board,
    source: String,
): Map<Int, GameObjectInfo> =
    board
        .snapshotDiff {
            board.game.action.moveToHand(board.human.battlefield.card(source), null)
            board.game.action.checkStaticAbilities(false)
        }.gameObjectsList
        .associateBy { it.instanceId }

private fun Board.fullState() = bundleBuilder().prepareFullState(game, counter.nextGsId()).result.gsm

private fun GameObjectInfo.manaRows(): List<Int> = uniqueAbilitiesList.map { it.grpId }.filter { it in 1001..1005 }

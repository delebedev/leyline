package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.types.SeatId
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.SearchReq

/**
 * Memoricide searches the target player's graveyard, hand and library in one choice.
 * The caster sees every card in the three zones and chooses among the named copies.
 */
class MemoricideTest :
    SessionTest({
        val puzzle =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=Memoricide
            humanbattlefield=Swamp;Swamp;Swamp;Swamp
            humanlibrary=Swamp;Swamp;Swamp;Swamp
            aihand=Divination;Divination;Forest
            aigraveyard=Divination
            ailibrary=Divination;Forest;Forest;Forest;Forest
            """.trimIndent()

        fun MatchFlowHarness.divinations(zone: ZoneType) = ai.getZone(zone).cards.count { it.name == "Divination" }

        /** Casts Memoricide at the AI naming Divination and returns the search request it resolves through. */
        fun MatchFlowHarness.castNamingDivination(): SearchReq? {
            val start = messageSnapshot()
            castSpellByName("Memoricide") shouldBe true
            passUntil(maxPasses = 5) { messagesSince(start).any { it.hasSelectTargetsReq() } } shouldBe true
            selectTargets(listOf(2))
            passUntil(maxPasses = 5) { messagesSince(start).any { it.hasStringInputReq() || it.hasSearchReq() } } shouldBe true
            respondToCardName("Divination")
            passUntil(maxPasses = 5) {
                messagesSince(start).any { it.hasSearchReq() } || game().stack.size() == 0
            }
            return messagesSince(start).lastOrNull { it.hasSearchReq() }?.searchReq
        }

        session("the search offers named copies from the graveyard, revealed hand and library", puzzle = puzzle, fullControl = true) {
            val search = castNamingDivination()
            withClue("Memoricide resolves through one search") { search shouldNotBe null }
            search!!
            val handIds = ai.getZone(ZoneType.Hand).cards.map { bridge.instanceId(it) }
            val libraryIds = ai.getZone(ZoneType.Library).cards.map { bridge.instanceId(it) }
            val graveyardIds = ai.getZone(ZoneType.Graveyard).cards.map { bridge.instanceId(it) }

            assertSoftly {
                search.zonesToSearchList shouldContainExactlyInAnyOrder
                    listOf(ZoneIds.libraryOf(2), ZoneIds.graveyardOf(2), ZoneIds.handOf(2))
                search.itemsToSearchList shouldContainExactlyInAnyOrder handIds + libraryIds + graveyardIds
                // protocol: SearchReq.sought-subset
                search.itemsSoughtList.map { cardByIid(it)?.name } shouldBe List(4) { "Divination" }
                search.itemsToSearchList.containsAll(search.itemsSoughtList) shouldBe true
                // protocol: SearchReq.items-published
                search.itemsToSearchList.forEach { id ->
                    withClue("SearchReq names unprojected id $id") { accumulator.objects.containsKey(id) shouldBe true }
                }
            }

            respondToSearch(search.itemsSoughtList.toList())
            passUntilResolved()

            assertSoftly {
                divinations(ZoneType.Exile) shouldBe 4
                divinations(ZoneType.Hand) shouldBe 0
                divinations(ZoneType.Library) shouldBe 0
                divinations(ZoneType.Graveyard) shouldBe 0
                ai.getZone(ZoneType.Hand).cards.map { it.name } shouldBe listOf("Forest")
                ai.getZone(ZoneType.Library).size() shouldBe 4
            }
        }

        session("only the chosen copies are exiled", puzzle = puzzle, fullControl = true) {
            val search = checkNotNull(castNamingDivination())
            // The probe DSL resolves one copy per name, so take the two hand copies from the offered ids.
            val handDivinations = search.itemsSoughtList.filter { cardByIid(it)?.zone?.zoneType == ZoneType.Hand }
            handDivinations.size shouldBe 2

            respondToSearch(handDivinations)
            passUntilResolved()

            assertSoftly {
                search.itemsSoughtList.size shouldBe 4
                divinations(ZoneType.Exile) shouldBe 2
                divinations(ZoneType.Hand) shouldBe 0
                divinations(ZoneType.Graveyard) shouldBe 1
                divinations(ZoneType.Library) shouldBe 1
            }
        }

        session(
            "copies only in the revealed hand are still offered through the search",
            puzzle = puzzle.replace("aigraveyard=Divination\n", "").replace("ailibrary=Divination;", "ailibrary="),
            fullControl = true,
        ) {
            val search = castNamingDivination()
            withClue("Memoricide resolves through one search") { search shouldNotBe null }
            // The search shows the hand itself; a later single choice must not route through a stale hand reveal.
            withClue("hand reveal still active while the search is pending") {
                bridge.promptBridge(SeatId(1)).journal.activeRevealEntry() shouldBe null
            }

            respondToSearch(search!!.itemsSoughtList.toList())
            passUntilResolved()

            assertSoftly {
                search.itemsSoughtList.map { cardByIid(it)?.name } shouldBe listOf("Divination", "Divination")
                search.zonesToSearchList shouldContainExactlyInAnyOrder listOf(ZoneIds.libraryOf(2), ZoneIds.handOf(2))
                divinations(ZoneType.Exile) shouldBe 2
                ai.getZone(ZoneType.Hand).cards.map { it.name } shouldBe listOf("Forest")
            }
        }
    })

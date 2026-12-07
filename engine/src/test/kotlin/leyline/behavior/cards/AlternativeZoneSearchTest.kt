package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beInHandOf
import leyline.testkit.beInLibraryOf
import leyline.testkit.beMissingFrom
import leyline.testkit.beOnBattlefieldOf
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.IdType
import wotc.mtgo.gre.external.messaging.Messages.SelectionContext
import wotc.mtgo.gre.external.messaging.Messages.SelectionListType

/**
 * "You may search your library and/or graveyard for a card named X" asks one zone choice
 * over the searcher's library and graveyard, then searches exactly the chosen zones.
 */
class AlternativeZoneSearchTest :
    SessionTest({
        fun puzzle(
            library: String,
            graveyard: String,
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=Ral's Dispersal
            humanbattlefield=Island;Island;Island;Island;Island
            humanlibrary=$library
            humangraveyard=$graveyard
            aibattlefield=Grizzly Bears
            ailibrary=Forest;Forest;Forest;Forest
            """.trimIndent()

        val ral = "Ral, Caller of Storms"
        val library = ZoneIds.P1_LIBRARY
        val graveyard = ZoneIds.P1_GRAVEYARD

        /** Casts Ral's Dispersal at the Bears and returns the zone choice it resolves through. */
        fun MatchFlowHarness.castUntilZoneChoice(): GREToClientMessage {
            val start = messageSnapshot()
            castSpellByName("Ral's Dispersal") shouldBe true
            passUntil(maxPasses = 5) { messagesSince(start).any { it.hasSelectTargetsReq() } } shouldBe true
            selectTargets(listOf(bridge.instanceId(ai.getZone(ZoneType.Battlefield).cards.single { it.name == "Grizzly Bears" })))
            passUntil(maxPasses = 5) { messagesSince(start).any { it.hasSelectNReq() } } shouldBe true
            withClue("no per-zone yes/no question precedes the zone choice") {
                messagesSince(start).count { it.hasOptionalActionMessage() } shouldBe 0
            }
            return messagesSince(start).last { it.hasSelectNReq() }
        }

        session(
            "the search asks one zone choice over the searcher's library and graveyard",
            puzzle = puzzle("$ral;Island", ral),
            fullControl = true,
        ) {
            val message = castUntilZoneChoice()
            val req = message.selectNReq
            assertSoftly {
                message.prompt.promptId shouldBe PromptIds.SELECT_ZONES_TO_SEARCH
                req.context shouldBe SelectionContext.Resolution_a163
                req.listType shouldBe SelectionListType.Dynamic
                req.idType shouldBe IdType.ZoneInstanceId
                req.idsList shouldBe listOf(library, graveyard)
                req.minSel shouldBe 0
                req.maxSel shouldBe 2
            }
        }

        session(
            "a search that is not optional over three zones requires a zone and offers cards from the chosen zone only",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Altanak, the Thrice-Called
                humangraveyard=Say Its Name;Say Its Name;Say Its Name
                humanlibrary=Altanak, the Thrice-Called;Island;Island
                ailibrary=Forest;Forest;Forest;Forest
                """.trimIndent(),
            fullControl = true,
        ) {
            val start = messageSnapshot()
            activateAbilityFromGraveyard("Say Its Name") shouldBe true
            val cost = messagesSince(start).last { it.hasPayCostsReq() }.payCostsReq
            respondToEffectCost(
                cost.effectCostReq.costSelection.idsList
                    .take(2),
            )
            passUntil(maxPasses = 5) { messagesSince(start).any { it.hasSelectNReq() } } shouldBe true
            val message = messagesSince(start).last { it.hasSelectNReq() }
            assertSoftly {
                messagesSince(start).count { it.hasOptionalActionMessage() } shouldBe 0
                message.prompt.promptId shouldBe PromptIds.SELECT_ZONES_TO_SEARCH
                message.selectNReq.idsList shouldBe listOf(library, graveyard, ZoneIds.P1_HAND)
                message.selectNReq.minSel shouldBe 1
                message.selectNReq.maxSel shouldBe 3
            }
            val afterChoice = messageSnapshot()
            respondToSelectN(listOf(ZoneIds.P1_HAND))
            val pick = messagesSince(afterChoice).last { it.hasSelectNReq() }.selectNReq
            val inHand = bridge.instanceId(human.getZone(ZoneType.Hand).cards.single { it.name == "Altanak, the Thrice-Called" })
            pick.idsList shouldBe listOf(inHand)
            respondToSelectN(listOf(inHand))
            passUntil(maxPasses = 5) { game().stack.size() == 0 } shouldBe true
            assertSoftly {
                messagesSince(afterChoice).count { it.hasOptionalActionMessage() || it.hasSearchReq() } shouldBe 0
                "Altanak, the Thrice-Called" should beOnBattlefieldOf(human)
                "Altanak, the Thrice-Called" should beInLibraryOf(human)
                "Altanak, the Thrice-Called" should beMissingFrom(ZoneType.Hand, human)
                bridge.hasPendingNonActionInteraction() shouldBe false
            }
        }

        data class Case(
            val name: String,
            val library: String,
            val graveyard: String,
            val chosen: List<Int>,
            val ralFrom: ZoneType?,
            val searches: Boolean,
        )

        val cases =
            listOf(
                Case("library only, choosing the library", "$ral;Island", "Island", listOf(library), ZoneType.Library, searches = true),
                Case(
                    "graveyard only, choosing the graveyard",
                    "Island;Island",
                    ral,
                    listOf(graveyard),
                    ZoneType.Graveyard,
                    searches = false,
                ),
                Case("both zones, choosing both", "$ral;Island", ral, listOf(library, graveyard), ZoneType.Graveyard, searches = true),
                Case("both zones, choosing neither", "$ral;Island", ral, emptyList(), null, searches = false),
                Case("neither zone, choosing both", "Island;Island", "Island", listOf(library, graveyard), null, searches = false),
            )

        for (case in cases) {
            session(
                "Ral's Dispersal with Ral in ${case.name} searches exactly the chosen zones",
                puzzle = puzzle(case.library, case.graveyard),
                fullControl = true,
            ) {
                castUntilZoneChoice()
                val start = messageSnapshot()
                respondToSelectN(case.chosen)
                passUntil(maxPasses = 5) { messagesSince(start).any { it.hasSearchReq() } || game().stack.size() == 0 }
                withClue("a library search with a legal card opens one search") {
                    messagesSince(start).count { it.hasSearchReq() } shouldBe if (case.searches) 1 else 0
                }
                messagesSince(start).lastOrNull { it.hasSearchReq() }?.let { search ->
                    val ralIds =
                        case.ralFrom
                            ?.let { zone ->
                                human
                                    .getZone(zone)
                                    .cards
                                    .filter { it.name == ral }
                                    .map { bridge.instanceId(it) }
                            }.orEmpty()
                    respondToSearch(
                        search.searchReq.itemsToSearchList
                            .filter { it in ralIds }
                            .take(1),
                    )
                }
                passUntil(maxPasses = 5) { game().stack.size() == 0 } shouldBe true
                assertSoftly {
                    withClue("no yes/no question follows the zone choice") {
                        messagesSince(start).count { it.hasOptionalActionMessage() } shouldBe 0
                    }
                    isGameOver() shouldBe false
                    "Grizzly Bears" should beInHandOf(ai)
                    when (case.ralFrom) {
                        null -> ral should beMissingFrom(ZoneType.Hand, human)
                        else -> ral should beInHandOf(human)
                    }
                    if (case.library.startsWith(ral) && case.ralFrom != ZoneType.Library) ral should beInLibraryOf(human)
                    if (case.graveyard == ral && case.ralFrom != ZoneType.Graveyard) ral should beInGraveyardOf(human)
                    bridge.hasPendingNonActionInteraction() shouldBe false
                }
            }
        }
    })

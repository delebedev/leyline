package leyline.session.targeting

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.assertGsIdChain
import wotc.mtgo.gre.external.messaging.Messages.ActionType

class SearchPromptSessionTest :
    SessionTest({
        for (chooseGraveyard in listOf(false, true)) {
            session(
                "Verdant Crescendo retains both search zones: choose graveyard=$chooseGraveyard",
                puzzle = """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=Verdant Crescendo
                    humanbattlefield=Forest;Forest;Forest;Forest
                    humangraveyard=Nissa, Nature's Artisan
                    humanlibrary=Forest;Nissa, Nature's Artisan;Island
                    ailibrary=Island;Island;Island
                """,
                fullControl = true,
            ) {
                val graveyardNissa = human.graveyard.iid("Nissa, Nature's Artisan")
                val land = castSpellUntilSearchReq("Verdant Crescendo")
                respondToSearch(listOf(land.itemsSoughtList.first()))
                passUntil { allMessages.count { it.hasSearchReq() } == 2 }.shouldBeTrue()
                val search = allMessages.last { it.hasSearchReq() }.searchReq
                assertSoftly {
                    search.itemsSoughtCount shouldBe 2
                    search.itemsSoughtList shouldContain graveyardNissa
                    search.itemsToSearchList shouldContainAll search.itemsSoughtList
                    search.zonesToSearchList.toSet() shouldBe setOf(ZoneIds.P1_LIBRARY, ZoneIds.P1_GRAVEYARD)
                }
                val chosen = if (chooseGraveyard) graveyardNissa else search.itemsSoughtList.single { it != graveyardNissa }
                respondToSearch(listOf(chosen))
                passUntilResolved()
                assertSoftly {
                    human.hand.card("Nissa, Nature's Artisan").name shouldBe "Nissa, Nature's Artisan"
                    if (chooseGraveyard) {
                        human.library.card("Nissa, Nature's Artisan").name shouldBe "Nissa, Nature's Artisan"
                    } else {
                        human.graveyard.card("Nissa, Nature's Artisan").name shouldBe "Nissa, Nature's Artisan"
                    }
                }
            }
        }

        session(
            "Opposition Agent controls an opponent search and exiles the chosen card",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Scheming Symmetry
                humanbattlefield=Opposition Agent;Swamp;Forest;Forest
                humanlibrary=Forest;Island
                ailibrary=Grizzly Bears;Mountain
                """,
        ) {
            val originalController = ai.controller
            castSpellByName("Scheming Symmetry").shouldBeTrue()
            selectTargets(listOf(1, 2))
            passUntil { allMessages.any { it.hasSearchReq() } }.shouldBeTrue()
            val first = allMessages.last { it.hasSearchReq() }.searchReq
            respondToSearch(listOf(first.itemsSoughtList.first()))
            passUntil { allMessages.count { it.hasSearchReq() } == 2 }.shouldBeTrue()
            val second = allMessages.last { it.hasSearchReq() }.searchReq
            second.zonesToSearchList shouldBe listOf(ZoneIds.P2_LIBRARY)
            val chosen = ai.library.iid("Grizzly Bears")
            respondToSearch(listOf(chosen))
            passUntilResolved()
            assertSoftly {
                ai.exile.card("Grizzly Bears").name shouldBe "Grizzly Bears"
                ai.controller shouldBe originalController
                ai.controllingPlayer shouldBe null
            }
            val exiledCard = ai.exile.iid("Grizzly Bears")
            val cast =
                allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.single {
                    it.actionType == ActionType.Cast && it.instanceId == exiledCard
                }
            submitAction(cast)
            passUntilResolved()
            human.battlefield.card("Grizzly Bears").name shouldBe "Grizzly Bears"
        }
        session(
            "Opposition Agent permits playing the opponent's exiled land",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Scheming Symmetry
                humanbattlefield=Opposition Agent;Swamp
                humanlibrary=Forest;Island
                ailibrary=Mountain;Mountain
                """,
        ) {
            val originalController = ai.controller
            castSpellByName("Scheming Symmetry").shouldBeTrue()
            selectTargets(listOf(1, 2))
            passUntil { allMessages.any { it.hasSearchReq() } }.shouldBeTrue()
            respondToSearch(
                listOf(
                    allMessages
                        .last { it.hasSearchReq() }
                        .searchReq.itemsSoughtList
                        .first(),
                ),
            )
            passUntil { allMessages.count { it.hasSearchReq() } == 2 }.shouldBeTrue()
            respondToSearch(listOf(ai.library.iid("Mountain")))
            passUntilResolved()
            assertSoftly {
                ai.exile.card("Mountain").name shouldBe "Mountain"
                ai.controller shouldBe originalController
                playLand("Mountain").shouldBeTrue()
                human.battlefield.card("Mountain").name shouldBe "Mountain"
            }
        }
        session(
            "search response keeps playback diffs before post-search state",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Sylvan Ranger
                humanbattlefield=Forest;Forest
                humanlibrary=Mountain;Mountain
                aibattlefield=Forest
                ailibrary=Forest
                """,
        ) {
            castSpellUntilSearchReq("Sylvan Ranger")
            val searchMessage = allMessages.last { it.hasSearchReq() }
            val searchReq = searchMessage.searchReq
            searchReq.itemsSoughtList.shouldNotBeEmpty()
            check(searchReq.sourceId != 0) { "Triggered search must retain its engine-side source identity" }
            val hostId =
                searchMessage.prompt.parametersList
                    .first()
                    .numberValue
            check(hostId != 0) {
                "Triggered search must retain its host-card identity"
            }
            check(searchReq.sourceId != hostId) { "Triggered search ability and host identities must remain distinct" }
            val requestIndex = allMessages.indexOfLast { it.hasSearchReq() }
            val libraryIids = searchReq.itemsSoughtList.toSet()
            check(
                allMessages
                    .take(requestIndex)
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.gameObjectsList }
                    .any { it.instanceId in libraryIids },
            ) { "Library objects must be published before SearchReq" }

            respondToSearch(listOf(searchReq.itemsSoughtList.first()))
            human.hand.card("Mountain").name shouldBe "Mountain"

            assertGsIdChain(allMessages, context = "search response playback drain")
        }

        session(
            "Mystical Teachings with no flash card in library offers a flat search",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Mystical Teachings
                humanbattlefield=Island;Island;Island;Island
                humanlibrary=Lightning Bolt;Brainstorm;Forest
                ailibrary=Mountain;Mountain;Mountain
            """,
        ) {
            val bolt = human.library.iid("Lightning Bolt")
            val search = castSpellUntilSearchReq("Mystical Teachings")
            assertSoftly {
                allMessages.none { it.hasSearchFromGroupsReq() }.shouldBeTrue()
                search.itemsSoughtList.toSet() shouldBe setOf(bolt, human.library.iid("Brainstorm"))
            }
            respondToSearch(listOf(bolt))
            passUntilResolved()
            assertSoftly {
                human.hand.card("Lightning Bolt").name shouldBe "Lightning Bolt"
                human.library.card("Brainstorm").name shouldBe "Brainstorm"
            }
        }

        session(
            "a search for any card is titled as one, not as a basic land search",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Diabolic Tutor
                humanbattlefield=Swamp;Swamp;Swamp;Swamp
                humanlibrary=Grizzly Bears;Island
                ailibrary=Forest
                """,
        ) {
            castSpellUntilSearchReq("Diabolic Tutor")
            allMessages.last { it.hasSearchReq() }.prompt.promptId shouldBe PromptIds.SEARCH_CARD
        }

        session(
            "a tutor to hand for a basic land is titled as a basic land search",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Sylvan Ranger
                humanbattlefield=Forest;Forest
                humanlibrary=Swamp;Grizzly Bears
                ailibrary=Forest
                """,
        ) {
            castSpellUntilSearchReq("Sylvan Ranger")
            // protocol: SearchReq.general-prompts
            // protocol: SearchReq.prompt-by-sought
            allMessages.last { it.hasSearchReq() }.prompt.promptId shouldBe PromptIds.SEARCH_BASIC_LAND
        }

        for ((card, cycling, prompt) in listOf(
            Triple("Troll of Khazad-dûm", "Swampcycling", PromptIds.SEARCH_SWAMP),
            Triple("Marauding Brinefang", "Islandcycling", PromptIds.SEARCH_ISLAND),
            Triple("Bedhead Beastie", "Mountaincycling", PromptIds.SEARCH_MOUNTAIN),
            Triple("A.I.M. Scientists", "Basic landcycling", PromptIds.SEARCH_BASIC_LAND),
        )) {
            session(
                "$cycling is titled by the type it searches for",
                puzzle = """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20

                    humanhand=$card
                    humanbattlefield=Swamp;Island;Island
                    humanlibrary=Swamp;Island;Mountain;Grizzly Bears
                    ailibrary=Forest
                    """,
            ) {
                check(activateAbilityFromHand(card)) { "Could not cycle $card" }
                check(passUntil { allMessages.any { it.hasSearchReq() } }) { "$cycling sent no search" }
                // protocol: SearchReq.typecycling-prompt
                allMessages.last { it.hasSearchReq() }.prompt.promptId shouldBe prompt
            }
        }
    })

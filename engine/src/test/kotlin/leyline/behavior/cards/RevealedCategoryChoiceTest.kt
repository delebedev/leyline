package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest
import leyline.testkit.allGameObjects
import leyline.testkit.beInExileOf
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beInHandOf
import leyline.testkit.beInLibraryOf
import leyline.testkit.beOnBattlefieldOf
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.SelectNReq

/**
 * "Reveal the top N cards; choose a creature card and/or a land card from among them" asks
 * once per category over the revealed library cards, each choice optional and single.
 */
class RevealedCategoryChoiceTest :
    SessionTest({
        session(
            "Sanar picks from the revealed cards by color, then lets the chosen card be cast",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Upkeep
                HumanLife=20
                AILife=20
                humanhand=Demonic Tutor
                humanbattlefield=Sanar, Innovative First-Year;Island;Mountain;Swamp;Swamp
                humanlibrary=Island;Plains;Balmor, Battlemage Captain;Lightning Bolt;Counterspell;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val otherSeat = SeatId(OPPONENT_SEAT)
            bridge.cutCoordinator.registerViewer(otherSeat)
            val balmor = "Balmor, Battlemage Captain"
            val hiddenGrpIds = listOf("Counterspell", "Forest").map { checkNotNull(bridge.cardRepository.findGrpIdByName(it)) }
            val start = messageSnapshot()
            passUntil(maxPasses = 8) { pendingPrompt()?.hasOrderReq() == true } shouldBe true
            val order = checkNotNull(pendingPrompt()).orderReq.idsList
            val revealed = listOf("Island", "Plains", balmor, "Lightning Bolt")
            order.map { checkNotNull(cardByIid(it)).name } shouldContainExactlyInAnyOrder revealed
            respondToOrder(order)

            // protocol: SelectNReq.filtered-reveal
            val blue = checkNotNull(pendingPrompt())
            assertSoftly {
                blue.hasSelectNReq() shouldBe true
                blue.selectNReq.idsList.map { checkNotNull(cardByIid(it)).name } shouldContainExactly listOf(balmor)
                blue.selectNReq.unfilteredIdsList.map { checkNotNull(cardByIid(it)).name } shouldContainExactlyInAnyOrder revealed
                blue.selectNReq.minSel shouldBe 0
                blue.selectNReq.maxSel shouldBe 1
                blue.prompt.promptId shouldBe PromptIds.CHOOSE_CARD
                messagesSince(start).allGameObjects().filter { it.grpId in hiddenGrpIds } shouldBe emptyList()
            }
            val chosen = human.library.card(balmor)
            respondToSelectN(blue.selectNReq.idsList)
            val red = checkNotNull(pendingPrompt()).selectNReq
            assertSoftly {
                red.idsList.map { checkNotNull(cardByIid(it)).name } shouldContainExactly listOf("Lightning Bolt")
                red.unfilteredIdsList.map { checkNotNull(cardByIid(it)).name } shouldContainExactlyInAnyOrder (revealed - balmor)
                human.exile.card(balmor).id shouldBe chosen.id
            }
            respondToSelectN(emptyList())
            passUntilResolved()
            val otherView = bridge.cutCoordinator.drain(otherSeat).flatten()
            assertSoftly {
                game().stack.isEmpty shouldBe true
                balmor should beInExileOf(human)
                "Lightning Bolt" should beInLibraryOf(human)
                otherView.none { it.hasSelectNReq() || it.hasSearchReq() } shouldBe true
                otherView.allGameObjects().map { it.grpId } shouldContain
                    checkNotNull(bridge.cardRepository.findGrpIdByName("Lightning Bolt"))
                otherView.allGameObjects().filter { it.grpId in hiddenGrpIds } shouldBe emptyList()
                messagesSince(start).allGameObjects().filter { it.grpId in hiddenGrpIds } shouldBe emptyList()
            }

            val exiledId = human.exile.iid(balmor)
            val cast =
                allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.single {
                    it.actionType == ActionType.Cast && it.instanceId == exiledId
                }
            submitAction(cast)
            passUntilResolved()
            balmor should beOnBattlefieldOf(human)

            val tutor = castSpellUntilSearchReq("Demonic Tutor")
            val counterspell = human.library.iid("Counterspell")
            tutor.itemsSoughtList shouldContain counterspell
            respondToSearch(listOf(counterspell))
            passUntilResolved()
            "Counterspell" should beInHandOf(human)
        }

        session(
            "Relentless Pursuit offers each revealed category and puts the chosen cards into hand",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Relentless Pursuit
                humanbattlefield=Forest;Forest;Forest
                humanlibrary=Grizzly Bears;Mountain;Lightning Bolt;Shock;Island
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val categories = mutableListOf<List<String>>()
            var req = castSpellUntilSelectNReq("Relentless Pursuit")
            repeat(2) {
                categories += req.idsList.map { checkNotNull(cardByIid(it)).name }
                // protocol: SelectNReq.filtered-reveal - every revealed card is shown, only the category is selectable.
                assertSoftly {
                    req.minSel shouldBe 0
                    req.maxSel shouldBe 1
                    req.unfilteredIdsList.map { checkNotNull(cardByIid(it)).name } shouldContainExactlyInAnyOrder
                        listOf("Grizzly Bears", "Mountain", "Lightning Bolt", "Shock")
                    allMessages.last { it.hasSelectNReq() }.prompt.promptId shouldBe PromptIds.CHOOSE_CARD
                }
                respondToSelectN(req.idsList)
                req = lastSelectNReq()
            }
            passUntilResolved()

            assertSoftly {
                categories shouldContainExactlyInAnyOrder listOf(listOf("Grizzly Bears"), listOf("Mountain"))
                "Grizzly Bears" should beInHandOf(human)
                "Mountain" should beInHandOf(human)
                listOf("Lightning Bolt", "Shock", "Relentless Pursuit").forEach { it should beInGraveyardOf(human) }
            }
        }

        session(
            "Ojer Kaslem's combat damage trigger offers each revealed category and puts the chosen cards onto the battlefield",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Ojer Kaslem, Deepest Growth
                humanlibrary=Grizzly Bears;Forest;Lightning Bolt;Shock;Island;Mountain;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            fullControl = true,
        ) {
            passUntil(maxPasses = 10) { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
            val start = messageSnapshot()
            declareAttackers(listOf(human.battlefield.iid("Ojer Kaslem, Deepest Growth")))
            val categories = mutableListOf<List<String>>()
            repeat(2) { index ->
                passUntil(maxPasses = 10) { messagesSince(start).count { it.hasSelectNReq() } > index } shouldBe true
                val req = messagesSince(start).last { it.hasSelectNReq() }.selectNReq
                categories += req.idsList.map { checkNotNull(cardByIid(it)).name }
                // protocol: SelectNReq.filtered-reveal
                assertSoftly {
                    req.minSel shouldBe 0
                    req.unfilteredIdsList.map { checkNotNull(cardByIid(it)).name } shouldContainExactlyInAnyOrder
                        listOf("Grizzly Bears", "Forest", "Lightning Bolt", "Shock", "Island", "Mountain")
                    messagesSince(start).last { it.hasSelectNReq() }.prompt.promptId shouldBe PromptIds.CHOOSE_CARD
                }
                respondToSelectN(req.idsList.take(1))
            }
            passUntil(maxPasses = 10) { game().stack.isEmpty } shouldBe true

            assertSoftly {
                categories.map { it.first() } shouldContainExactlyInAnyOrder listOf("Grizzly Bears", "Forest")
                "Grizzly Bears" should beOnBattlefieldOf(human)
                "Forest" should beOnBattlefieldOf(human)
            }
        }

        session(
            "Green Sun's Twilight with X=1 offers each revealed category and puts the chosen cards into hand",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Green Sun's Twilight
                humanbattlefield=Forest;Forest
                humanlibrary=Grizzly Bears;Mountain;Lightning Bolt;Island
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            nextNumericInput(1)
            val chosen = mutableListOf<String>()
            var req = castSpellUntilSelectNReq("Green Sun's Twilight")
            repeat(2) {
                chosen += req.idsList.map { checkNotNull(cardByIid(it)).name }
                // protocol: SelectNReq.filtered-reveal
                assertSoftly {
                    req.unfilteredIdsList.map { checkNotNull(cardByIid(it)).name } shouldContainExactlyInAnyOrder
                        listOf("Grizzly Bears", "Mountain")
                    allMessages.last { it.hasSelectNReq() }.prompt.promptId shouldBe PromptIds.CHOOSE_CARD
                }
                respondToSelectN(req.idsList)
                req = lastSelectNReq()
            }
            passUntilResolved()

            assertSoftly {
                chosen shouldContainExactlyInAnyOrder listOf("Grizzly Bears", "Mountain")
                "Grizzly Bears" should beInHandOf(human)
                "Mountain" should beInHandOf(human)
                "Green Sun's Twilight" should beInGraveyardOf(human)
            }
        }

        session(
            "Green Sun's Twilight asks again after both picks are skipped, still showing every revealed card",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Green Sun's Twilight
                humanbattlefield=Forest;Forest
                humanlibrary=Grizzly Bears;Mountain;Lightning Bolt;Island
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            nextNumericInput(1)
            val requests = mutableListOf<SelectNReq>()
            var req = castSpellUntilSelectNReq("Green Sun's Twilight")
            repeat(4) { index ->
                requests += req
                respondToSelectN(if (index < 2) emptyList() else req.idsList)
                req = lastSelectNReq()
            }
            passUntilResolved()

            // protocol: SelectNReq.filtered-reveal
            assertSoftly {
                requests.forEach { request ->
                    request.idsList.size shouldBe 1
                    request.unfilteredIdsList.map { checkNotNull(cardByIid(it)).name } shouldContainExactlyInAnyOrder
                        listOf("Grizzly Bears", "Mountain")
                }
                "Grizzly Bears" should beInHandOf(human)
                "Mountain" should beInHandOf(human)
            }
        }
    })

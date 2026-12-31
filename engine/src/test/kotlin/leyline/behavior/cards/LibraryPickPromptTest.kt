package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beInHandOf
import leyline.testkit.lastGsmMatching
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.ParameterType
import wotc.mtgo.gre.external.messaging.Messages.Visibility

class LibraryPickPromptTest :
    SessionTest({
        fun board(spell: String) =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$spell
            humanbattlefield=Island;Island;Island
            humanlibrary=Plains;Mountain;Swamp;Forest
            ailibrary=Plains;Mountain;Swamp;Forest
            """.trimIndent()

        session("Confounding Riddle asks for one card in hand and puts the rest in the graveyard", puzzle = board("Confounding Riddle")) {
            val modal = castSpellUntilCastingTimeOptionsReq("Confounding Riddle")
            respondModalChoice(
                listOf(
                    modal.castingTimeOptionReqList
                        .single()
                        .modalReq.modalOptionsList
                        .first()
                        .grpId,
                ),
            )
            passUntil(maxPasses = 4) { pendingPrompt()?.hasSelectNReq() == true } shouldBe true
            val message = checkNotNull(pendingPrompt())
            val req = message.selectNReq
            val shownIds = req.idsList
            val shownCards = shownIds.map { checkNotNull(cardByIid(it)).name }
            val state = checkNotNull(allMessages.lastGsmMatching { it.gameStateId == message.gameStateId && it.pendingMessageCount > 0 })

            assertSoftly {
                // protocol: SelectNReq.library-pick-to-hand
                message.prompt.promptId shouldBe 1975
                message.prompt.parametersList.map { Triple(it.parameterName, it.type, it.numberValue) } shouldBe
                    listOf(Triple("CardId", ParameterType.Number, req.sourceId), Triple("CardId", ParameterType.Number, 1))
                cardByIid(req.sourceId)?.name shouldBe "Confounding Riddle"
                req.prompt.parametersList.map { Triple(it.parameterName, it.type, it.promptId) } shouldBe
                    listOf(Triple("Parameter", ParameterType.PromptId, 1))
                message.allowCancel shouldBe AllowCancel.No_a526
                req.minSel shouldBe 1
                req.maxSel shouldBe 1
                req.unfilteredIdsList shouldContainExactlyInAnyOrder shownIds
                shownCards shouldContainExactlyInAnyOrder listOf("Plains", "Mountain", "Swamp", "Forest")
                val candidates = state.gameObjectsList.filter { it.instanceId in shownIds }
                candidates.map { it.instanceId } shouldContainExactlyInAnyOrder shownIds
                candidates.forEach {
                    it.visibility shouldBe Visibility.Private
                    it.zoneId shouldBe ZoneIds.libraryOf(1)
                    it.viewersList shouldBe listOf(1)
                }
            }

            respondToSelectN(shownIds.take(1))
            passUntilResolved()
            assertSoftly {
                shownCards.first() should beInHandOf(human)
                shownCards.drop(1).forEach { it should beInGraveyardOf(human) }
                allMessages.count { it.hasOrderReq() } shouldBe 0
            }
        }

        session(
            "Telling Time uses a neutral prompt for the pick that goes back on top",
            puzzle = board("Telling Time"),
            forgeCatalog = true,
        ) {
            val handPick = castSpellUntilSelectNReq("Telling Time")
            val pickedForHand = checkNotNull(cardByIid(handPick.idsList.first())).name
            respondToSelectN(handPick.idsList.take(1))
            val topPick = checkNotNull(pendingPrompt()?.takeIf { it.hasSelectNReq() })
            val pickedForTop = checkNotNull(cardByIid(topPick.selectNReq.idsList.first())).name

            assertSoftly {
                topPick.prompt.promptId shouldBe PromptIds.CHOOSE_CARD
                topPick.selectNReq.minSel shouldBe 1
                topPick.selectNReq.maxSel shouldBe 1
                topPick.selectNReq.idsCount shouldBe 2
            }
            respondToSelectN(topPick.selectNReq.idsList.take(1))
            passUntilResolved()
            assertSoftly {
                pickedForHand should beInHandOf(human)
                human
                    .getZone(ZoneType.Library)
                    .cards
                    .first()
                    .name shouldBe pickedForTop
            }
        }

        session(
            "Bamboozle uses a neutral prompt for two cards going to the opponent's graveyard",
            puzzle = board("Bamboozle"),
            forgeCatalog = true,
        ) {
            val req =
                castSpellUntilSelectNReq("Bamboozle") {
                    passUntil(maxPasses = 4) { pendingPrompt()?.hasSelectTargetsReq() == true } shouldBe true
                    selectTargets(listOf(2))
                    passUntil(maxPasses = 4) { pendingPrompt()?.hasSelectNReq() == true } shouldBe true
                }
            val picks = req.idsList.take(2)
            val pickedCards = picks.map { checkNotNull(cardByIid(it)).name }
            assertSoftly {
                checkNotNull(pendingPrompt()).prompt.promptId shouldBe PromptIds.CHOOSE_CARD
                req.minSel shouldBe 2
                req.maxSel shouldBe 2
                req.idsCount shouldBe 4
            }
            respondToSelectN(picks)
            val order = checkNotNull(pendingPrompt()?.takeIf { it.hasOrderReq() }).orderReq
            order.idsList shouldContainExactlyInAnyOrder req.idsList.drop(2)
            respondToOrder(order.idsList)
            passUntilResolved()
            pickedCards.forEach { it should beInGraveyardOf(ai) }
        }
    })

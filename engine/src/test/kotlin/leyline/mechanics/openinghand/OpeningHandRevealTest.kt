package leyline.mechanics.openinghand

import forge.ai.PlayerControllerAi
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.IntegrationTag
import leyline.game.data.ForgeCardRepository
import leyline.game.mapping.PromptIds
import leyline.testkit.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/** An opening-hand ability that is not a battlefield put, such as Devourer of Destiny's reveal (CR 103.6). */
class OpeningHandRevealTest :
    FunSpec({
        tags(IntegrationTag)

        val deck = "30 Devourer of Destiny\n30 Wastes"

        fun harness() =
            MatchFlowHarness(seed = 7L, deckList = deck, opponentDeckList = deck, cardRepositoryOverride = ForgeCardRepository.open())

        fun MatchFlowHarness.openingHandRequests() =
            allMessages.filter { msg ->
                msg.hasActionsAvailableReq() &&
                    msg.actionsAvailableReq.actionsList.any { it.actionType == ActionType.OpeningHandAction }
            }

        fun GREToClientMessage.openingHandActions() =
            actionsAvailableReq.actionsList.filter { it.actionType == ActionType.OpeningHandAction }

        test("revealing Devourer of Destiny from the opening hand digs four at the first upkeep") {
            val h = harness()
            try {
                h.holdNextOpeningHandActions()
                h.connect()
                // protocol: OpeningHand.actions-request
                val request = h.openingHandRequests().first()
                val sources = request.openingHandActions().map { h.cardByIid(it.instanceId) }
                val turnAtOffer = h.game().phaseHandler.turn
                h.respondToOpeningHandActions(take = listOf("Devourer of Destiny"))
                val player = h.human
                val exiled =
                    h.passUntil(maxPasses = 20) {
                        h.pendingPrompt()?.takeIf { it.hasSelectNReq() }?.let { h.respondToSelectN(it.selectNReq.idsList.take(1)) }
                        player.getZone(ZoneType.Exile).cards.size >= 3
                    }
                assertSoftly {
                    request.prompt.promptId shouldBe PromptIds.OPENING_HAND_ACTIONS
                    request.actionsAvailableReq.actionsList
                        .last()
                        .actionType shouldBe ActionType.Pass
                    turnAtOffer shouldBe 0
                    sources.shouldNotBeEmpty()
                    sources.map { it?.name } shouldBe sources.map { "Devourer of Destiny" }
                    sources.map { it?.zone?.zoneType } shouldBe sources.map { ZoneType.Hand }
                    request
                        .openingHandActions()
                        .map { it.abilityGrpId }
                        .toSet()
                        .size shouldBe 1
                    exiled.shouldBeTrue()
                    player.getZone(ZoneType.Exile).cards.size shouldBeGreaterThanOrEqual 3
                    h.isGameOver() shouldBe false
                }
            } finally {
                h.shutdown()
            }
        }

        test("automatic answers decline the opening-hand reveal; the Forge AI opponent decides its own") {
            val h = harness()
            try {
                h.connect()
                val player = h.human
                h.passUntil(maxPasses = 20) { h.game().phaseHandler.turn >= 3 }
                assertSoftly {
                    // One request for the human seat, answered with a pass.
                    h.openingHandRequests().size shouldBe 1
                    h
                        .openingHandRequests()
                        .single()
                        .openingHandActions()
                        .map { h.cardByIid(it.instanceId)?.owner }
                        .toSet() shouldBe
                        setOf(player)
                    h.ai.controller.shouldBeInstanceOf<PlayerControllerAi>()
                    player.getZone(ZoneType.Exile).cards.shouldBeEmpty()
                    h.isGameOver() shouldBe false
                }
            } finally {
                h.shutdown()
            }
        }
    })

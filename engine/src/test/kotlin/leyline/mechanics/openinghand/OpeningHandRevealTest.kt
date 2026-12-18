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
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType

/** An opening-hand ability that is not a battlefield put, such as Devourer of Destiny's reveal (CR 103.6). */
class OpeningHandRevealTest :
    FunSpec({
        tags(IntegrationTag)

        val deck = "30 Devourer of Destiny\n30 Wastes"

        fun harness() =
            MatchFlowHarness(seed = 7L, deckList = deck, opponentDeckList = deck, cardRepositoryOverride = ForgeCardRepository.open())

        fun MatchFlowHarness.openingHandOffers() = allMessages.filter { it.type == GREMessageType.OptionalActionMessage_695e }

        test("revealing Devourer of Destiny from the opening hand digs four at the first upkeep") {
            val h = harness()
            try {
                h.holdNextOptionalAction()
                h.connect()
                // protocol: OpeningHand.reveal-offer
                val offer = h.openingHandOffers().first()
                val source = h.cardByIid(offer.optionalActionMessage.sourceId)
                val turnAtOffer = h.game().phaseHandler.turn
                h.respondToOptionalAction(accept = true)
                val player = h.human
                val exiled =
                    h.passUntil(maxPasses = 20) {
                        h.pendingPrompt()?.takeIf { it.hasSelectNReq() }?.let { h.respondToSelectN(it.selectNReq.idsList.take(1)) }
                        player.getZone(ZoneType.Exile).cards.size >= 3
                    }
                assertSoftly {
                    offer.prompt.promptId shouldBe PromptIds.OPTIONAL_ACTION
                    turnAtOffer shouldBe 0
                    source?.name shouldBe "Devourer of Destiny"
                    source?.zone?.zoneType shouldBe ZoneType.Hand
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
                    h.openingHandOffers().shouldNotBeEmpty()
                    h.openingHandOffers().map { h.cardByIid(it.optionalActionMessage.sourceId)?.owner } shouldBe
                        h.openingHandOffers().map { player }
                    h.ai.controller.shouldBeInstanceOf<PlayerControllerAi>()
                    player.getZone(ZoneType.Exile).cards.shouldBeEmpty()
                    h.isGameOver() shouldBe false
                }
            } finally {
                h.shutdown()
            }
        }
    })

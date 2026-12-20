package leyline.mechanics.openinghand

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.game.data.ForgeCardRepository
import leyline.game.mapping.PromptIds
import leyline.testkit.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AutoPassPriority
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/** Beginning the game with a card on the battlefield from the opening hand is the player's choice (CR 103.6). */
class OpeningHandBattlefieldPutTest :
    FunSpec({
        tags(IntegrationTag)

        val pass: Action = Action.newBuilder().setActionType(ActionType.Pass).build()

        fun MatchFlowHarness.requests() =
            allMessages.filter { msg ->
                msg.hasActionsAvailableReq() &&
                    msg.actionsAvailableReq.actionsList.any { it.actionType == ActionType.OpeningHandAction }
            }

        fun GREToClientMessage.offered() = actionsAvailableReq.actionsList.filter { it.actionType == ActionType.OpeningHandAction }

        fun MatchFlowHarness.axes(zone: ZoneType) = human.getZone(zone).cards.count { it.name == "Leyline Axe" }

        /** Seed 1 deals one Leyline Axe from [deck] "4 Leyline Axe" and seven from "60 Leyline Axe". */
        fun held(deck: String = "4 Leyline Axe\n56 Plains"): MatchFlowHarness =
            MatchFlowHarness(seed = 1L, deckList = deck).also {
                it.holdNextOpeningHandActions()
                it.connect()
            }

        fun MatchFlowHarness.toFirstTurn() {
            passUntil(maxPasses = 5) { game().phaseHandler.turn >= 1 }.shouldBeTrue()
        }

        /** The Forge ids of the offered cards, so their zones can be read after the game moves on and draws more. */
        fun MatchFlowHarness.forgeIds(offered: List<Action>) = offered.map { checkNotNull(cardByIid(it.instanceId)).id }

        fun MatchFlowHarness.zonesOf(ids: List<Int>) = ids.map { game().findById(it)?.zone?.zoneType }

        test("the request lists each opening-hand action with its card and ability, then a pass") {
            val h = held()
            try {
                // protocol: OpeningHand.actions-request, ActionsAvailableReq.opening-hand-actions
                val request = h.requests().single()
                val action = request.offered().single()
                assertSoftly {
                    request.prompt.promptId shouldBe PromptIds.OPENING_HAND_ACTIONS
                    request.allowCancel shouldBe AllowCancel.No_a526
                    request.actionsAvailableReq.actionsList.map { it.actionType } shouldBe
                        listOf(ActionType.OpeningHandAction, ActionType.Pass)
                    h.cardByIid(action.instanceId)?.name shouldBe "Leyline Axe"
                    h.cardByIid(action.instanceId)?.zone?.zoneType shouldBe ZoneType.Hand
                    action.grpId shouldBe 93842
                    action.abilityGrpId shouldBe 175903
                    h.game().phaseHandler.turn shouldBe 0
                }
            } finally {
                h.shutdown()
            }
        }

        test("taking the action begins the game with Leyline Axe on the battlefield") {
            val h = held()
            try {
                h.respondToOpeningHandActions(take = listOf("Leyline Axe"))
                h.toFirstTurn()
                assertSoftly {
                    h.axes(ZoneType.Battlefield) shouldBe 1
                    h.axes(ZoneType.Hand) shouldBe 0
                }
            } finally {
                h.shutdown()
            }
        }

        test("passing keeps Leyline Axe in hand") {
            val h = held()
            try {
                h.respondToOpeningHandActions(take = emptyList())
                h.toFirstTurn()
                assertSoftly {
                    h.axes(ZoneType.Hand) shouldBe 1
                    h.axes(ZoneType.Battlefield) shouldBe 0
                }
            } finally {
                h.shutdown()
            }
        }

        test("the automatic answer takes the put, as the game did before it asked") {
            val h = MatchFlowHarness(seed = 1L, deckList = "4 Leyline Axe\n56 Plains")
            try {
                h.connect()
                h.toFirstTurn()
                assertSoftly {
                    h.requests() shouldHaveSize 1
                    h.axes(ZoneType.Battlefield) shouldBe 1
                }
            } finally {
                h.shutdown()
            }
        }

        test("each taken action asks again about the rest, and a pass declines what remains") {
            val h = held("60 Leyline Axe")
            try {
                // protocol: ActionsAvailableReq.opening-hand-rerequest
                val first = h.requests().single()
                val ids = h.forgeIds(first.offered())
                h.submitOpeningHandResponse(listOf(first.offered().first()))
                val second = h.requests().last()
                h.submitOpeningHandResponse(listOf(pass))
                h.toFirstTurn()
                assertSoftly {
                    first.offered() shouldHaveSize 7
                    second.offered() shouldBe first.offered().drop(1)
                    h.requests() shouldHaveSize 2
                    h.zonesOf(ids) shouldBe listOf(ZoneType.Battlefield) + List(6) { ZoneType.Hand }
                }
            } finally {
                h.shutdown()
            }
        }

        test("several actions in one answer are not a client answer and take the default") {
            val h = held("60 Leyline Axe")
            try {
                val request = h.requests().single()
                val ids = h.forgeIds(request.offered())
                h.submitOpeningHandResponse(request.offered().take(2))
                h.toFirstTurn()
                assertSoftly {
                    h.requests() shouldHaveSize 1
                    h.zonesOf(ids) shouldBe List(7) { ZoneType.Battlefield }
                }
            } finally {
                h.shutdown()
            }
        }

        context("the Arena client's own answers, with Leyline Axe and Sphinx of Foresight in the opening hand") {
            // protocol: ActionsAvailableReq.opening-hand-response, ActionsAvailableReq.opening-hand-rerequest
            // Seed 30 deals one Leyline Axe, offered first, and one Sphinx of Foresight, and the player starts.
            fun axeAndSphinx(): MatchFlowHarness =
                MatchFlowHarness(
                    seed = 30L,
                    deckList = "4 Leyline Axe\n4 Sphinx of Foresight\n52 Island",
                    cardRepositoryOverride = ForgeCardRepository.open(),
                ).also {
                    it.holdNextOpeningHandActions()
                    it.connect()
                }

            fun MatchFlowHarness.offeredCard(name: String) = requests().last().offered().single { cardByIid(it.instanceId)?.name == name }

            /** Runs to the end of the player's first upkeep, where a revealed Sphinx of Foresight asks to scry 3. */
            fun MatchFlowHarness.toFirstUpkeepScry(): Boolean {
                passUntil(maxPasses = 10) { allMessages.any { it.hasGroupReq() } || game().phaseHandler.turn >= 2 }
                return allMessages.any { it.hasGroupReq() }
            }

            data class Outcome(
                val requests: Int,
                val axe: ZoneType?,
                val sphinx: ZoneType?,
                val scry: Boolean,
            )

            fun replay(answers: MatchFlowHarness.() -> Unit): Outcome {
                val h = axeAndSphinx()
                try {
                    val first = h.requests().single()
                    val (axe, sphinx) = h.forgeIds(listOf(h.offeredCard("Leyline Axe"), h.offeredCard("Sphinx of Foresight")))
                    first.actionsAvailableReq.actionsList.map { it.actionType } shouldBe
                        listOf(ActionType.OpeningHandAction, ActionType.OpeningHandAction, ActionType.Pass)
                    h.answers()
                    val scry = h.toFirstUpkeepScry()
                    return Outcome(h.requests().size, h.zonesOf(listOf(axe)).single(), h.zonesOf(listOf(sphinx)).single(), scry)
                } finally {
                    h.shutdown()
                }
            }

            test("both selected: Axe, then Sphinx from the re-request, and nothing more is asked") {
                replay {
                    submitOpeningHandResponse(listOf(offeredCard("Leyline Axe")), AutoPassPriority.No_a099)
                    requests()
                        .last()
                        .actionsAvailableReq.actionsList
                        .map { it.actionType } shouldBe
                        listOf(ActionType.OpeningHandAction, ActionType.Pass)
                    submitOpeningHandResponse(listOf(offeredCard("Sphinx of Foresight")), AutoPassPriority.No_a099)
                    pendingOpeningHandActions() shouldBe null
                } shouldBe Outcome(requests = 2, axe = ZoneType.Battlefield, sphinx = ZoneType.Hand, scry = true)
            }

            test("Sphinx deselected: Axe, then a pass on the re-request leaves Sphinx unrevealed in hand") {
                replay {
                    submitOpeningHandResponse(listOf(offeredCard("Leyline Axe")), AutoPassPriority.No_a099)
                    submitOpeningHandResponse(listOf(pass), AutoPassPriority.No_a099)
                } shouldBe Outcome(requests = 2, axe = ZoneType.Battlefield, sphinx = ZoneType.Hand, scry = false)
            }

            test("none selected: one pass, with no autoPassPriority, moves nothing") {
                replay {
                    submitOpeningHandResponse(listOf(pass))
                } shouldBe Outcome(requests = 1, axe = ZoneType.Hand, sphinx = ZoneType.Hand, scry = false)
            }
        }

        test("an answer naming no offered action takes the default instead of stalling the game") {
            val h = held()
            try {
                val stranger =
                    h
                        .requests()
                        .single()
                        .offered()
                        .single()
                        .toBuilder()
                        .setInstanceId(9_999)
                        .build()
                h.submitOpeningHandResponse(listOf(stranger))
                h.toFirstTurn()
                assertSoftly {
                    h.requests() shouldHaveSize 1
                    h.axes(ZoneType.Battlefield) shouldBe 1
                }
            } finally {
                h.shutdown()
            }
        }

        test("an empty answer takes the default put") {
            val h = held()
            try {
                h.submitOpeningHandResponse(emptyList())
                h.toFirstTurn()
                assertSoftly {
                    h.requests() shouldHaveSize 1
                    h.axes(ZoneType.Battlefield) shouldBe 1
                    h.axes(ZoneType.Hand) shouldBe 0
                }
            } finally {
                h.shutdown()
            }
        }

        test("Gemstone Caverns still asks which card to exile after it is taken") {
            // Seed 2 makes the player the non-starting player, which Gemstone Caverns needs.
            val h =
                MatchFlowHarness(
                    seed = 2L,
                    deckList = "30 Gemstone Caverns\n30 Plains",
                    cardRepositoryOverride = ForgeCardRepository.open(),
                )
            try {
                h.holdNextOpeningHandActions()
                h.connect()
                val offered = h.requests().single().offered()
                h.submitOpeningHandResponse(listOf(offered.first()))
                h.pendingOpeningHandActions()?.let { h.submitOpeningHandResponse(listOf(pass)) }
                val exileChoice = h.pendingPrompt()
                assertSoftly {
                    exileChoice?.hasSelectNReq() shouldBe true
                    h.human
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .count { it.name == "Gemstone Caverns" } shouldBe 1
                }
                h.respondToSelectN(exileChoice!!.selectNReq.idsList.take(1))
                h.toFirstTurn()
                h.human.getZone(ZoneType.Exile).cards shouldHaveSize 1
            } finally {
                h.shutdown()
            }
        }
    })

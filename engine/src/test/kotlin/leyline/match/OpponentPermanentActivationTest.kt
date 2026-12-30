package leyline.match

import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.IntegrationTag
import leyline.bridge.types.SeatId
import leyline.game.codes.DetailKeys
import leyline.game.mapping.ZoneIds
import leyline.testkit.TestCardRegistry
import leyline.testkit.annotationsOfType
import leyline.testkit.detailInt
import leyline.testkit.performAction
import leyline.tooling.headless.card
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.Phase

class OpponentPermanentActivationTest :
    FunSpec({
        tags(IntegrationTag)

        // protocol: UserActionTaken.seat-affector
        for (players in listOf(2, 4)) {
            test("at a table of $players people, an opponent can pay to draw and take the Goat") {
                val goat = "Oft-Nabbed Goat"
                val goatGrpId = TestCardRegistry.ensureCardRegistered(goat)
                val owner = players
                val deck =
                    if (players == 2) {
                        "40 Swamp\n20 $goat"
                    } else {
                        "[Commander]\n1 Sheoldred, Whispering One\n[Deck]\n73 Swamp\n26 $goat"
                    }
                val people = (1..players).toSet()
                val match =
                    if (players == 2) {
                        HumanMatchFixture("60 Forest", deck)
                    } else {
                        HumanMatchFixture(
                            landDeck("Ghalta, Primal Hunger", "Forest"),
                            landDeck("Etali, Primal Storm", "Mountain"),
                            variant = "commander",
                            moreDecks = listOf(landDeck("Isamaru, Hound of Konda", "Plains"), deck),
                            people = people,
                        )
                    }
                match.use {
                    match.keepAll() shouldBe people
                    var cast = false
                    val playedLands = mutableMapOf<Int, Int>()
                    val (_, priority) =
                        match.playUntil(
                            play = { seat, actions ->
                                val spell = actions.firstOrNull { it.actionType == ActionType.Cast && it.grpId == goatGrpId }
                                if (seat == owner && !cast && spell != null && playedLands[owner] == 3) {
                                    cast = true
                                    spell
                                } else {
                                    actions.firstOrNull { it.actionType == ActionType.Play_add3 }?.also {
                                        playedLands[seat] = (playedLands[seat] ?: 0) + 1
                                    }
                                }
                            },
                            stop = { seat, gre ->
                                cast &&
                                    seat == 1 &&
                                    gre.hasActionsAvailableReq() &&
                                    match.view(1).turnInfo?.let { it.activePlayer == 1 && it.phase == Phase.Main1_a549 } == true &&
                                    match.inZone(1, goatGrpId, ZoneIds.BATTLEFIELD).isNotEmpty()
                            },
                        )
                    val goatIid = match.inZone(1, goatGrpId, ZoneIds.BATTLEFIELD).single()
                    match
                        .view(1)
                        .objects
                        .getValue(goatIid)
                        .controllerSeatId shouldBe owner
                    val exposed = priority.actionsAvailableReq.actionsList
                    val payer = checkNotNull(match.bridge.getPlayer(SeatId(1)))
                    val controller = checkNotNull(match.bridge.getPlayer(SeatId(owner)))
                    assertSoftly {
                        payer.game.stack.size() shouldBe 0
                        payer.getCardsIn(ZoneType.Battlefield).count { !it.isTapped } shouldBeGreaterThan 0
                        controller.getCardsIn(ZoneType.Battlefield).count { !it.isTapped } shouldBeGreaterThan 0
                    }
                    val offer = exposed.filter { it.instanceId == goatIid }.shouldHaveSize(1).single()
                    val foreignOffers = exposed.filter { it.instanceId != 0 && match.view(1).objects[it.instanceId]?.controllerSeatId != 1 }
                    assertSoftly {
                        offer.actionType shouldBe ActionType.Activate_add3
                        offer.abilityGrpId shouldBeGreaterThan 0
                        offer.manaCostList.single().count shouldBe 1
                        offer.shouldStop shouldBe true
                        foreignOffers shouldBe listOf(offer)
                    }

                    if (players == 2) {
                        val proposal = match.copilotProposal(1)
                        assertSoftly {
                            proposal.respId shouldBe priority.msgId
                            proposal.intent shouldNotBe "unrealizable"
                            proposal.responses.shouldNotBeEmpty()
                        }
                    }

                    val ourTapped = payer.getCardsIn(ZoneType.Battlefield).count { it.isTapped }
                    val theirTapped = controller.getCardsIn(ZoneType.Battlefield).count { it.isTapped }
                    val handSize = payer.getCardsIn(ZoneType.Hand).size
                    match.reply(1, priority, performAction(offer))
                    match.playUntil({ _, _ -> null }) { seat, gre ->
                        gre.hasActionsAvailableReq() &&
                            match.view(seat).objects[goatIid]?.controllerSeatId == 1
                    }
                    assertSoftly {
                        payer.getCardsIn(ZoneType.Battlefield).count { it.isTapped } shouldBe ourTapped + 1
                        controller.getCardsIn(ZoneType.Battlefield).count { it.isTapped } shouldBe theirTapped
                        payer.getCardsIn(ZoneType.Hand).size shouldBe handSize + 1
                        payer.card(goat, ZoneType.Battlefield).getCounters(CounterEnumType.M1M1) shouldBe 1
                        match
                            .view(1)
                            .objects
                            .getValue(goatIid)
                            .ownerSeatId shouldBe owner
                    }
                    val activation =
                        match.greHistory(1).annotationsOfType(AnnotationType.UserActionTaken).single {
                            it.detailInt(DetailKeys.ACTION_TYPE) == ActionType.Activate_add3.number
                        }
                    val stackAbility =
                        match.greHistory(1).firstNotNullOf { gre ->
                            gre.gameStateMessage.gameObjectsList.firstOrNull {
                                it.type == GameObjectType.Ability && it.instanceId == activation.affectedIdsList.single()
                            }
                        }
                    assertSoftly {
                        activation.affectorId shouldBe 1
                        activation.detailInt(DetailKeys.ABILITY_GRP_ID) shouldBe offer.abilityGrpId
                        stackAbility.parentId shouldBe goatIid
                        stackAbility.ownerSeatId shouldBe owner
                        stackAbility.controllerSeatId shouldBe 1
                    }
                }
            }
        }
    })

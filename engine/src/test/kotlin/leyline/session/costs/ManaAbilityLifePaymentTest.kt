package leyline.session.costs

import forge.card.MagicColor
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionsReq
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/** Blood Celebrant makes one mana of any color for {B} and 1 life; K'rrik lets 2 life pay that {B}. */
class ManaAbilityLifePaymentTest :
    SessionTest({
        fun puzzle(
            battlefield: String,
            life: Int = 20,
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=$life
            AILife=20
            humanbattlefield=$battlefield
            humanlibrary=Forest;Forest
            ailibrary=Forest;Forest
            """.trimIndent()

        val withKrrik = "Blood Celebrant;K'rrik, Son of Yawgmoth;Swamp"

        for ((payment, life, blackLeft) in listOf(
            Triple(ManaColor.Black_afc9, 19, 0),
            Triple(ManaColor.Phyrexian_afc9, 17, 1),
        )) {
            session(
                "blue mana from Blood Celebrant under K'rrik, its black symbol answered $payment",
                puzzle = puzzle(withKrrik),
                fullControl = true,
            ) {
                activateMana("Swamp").shouldBeTrue()
                val request =
                    after {
                        activateMana(
                            "Blood Celebrant",
                            selectedColor = ManaColor.Blue_afc9,
                        ).shouldBeTrue()
                    }.expectOneCastingTimeOptionsReq()
                val row = request.castingTimeOptionReqList.single { it.hasSelectManaTypeReq() }
                row.selectManaTypeReq.manaColorsList shouldBe listOf(ManaColor.Phyrexian_afc9, ManaColor.Black_afc9)
                assertSoftly {
                    human.life shouldBe 20
                    human.manaPool.getAmountOfColor(MagicColor.BLACK) shouldBe 1
                }
                respondToManaTypeChoices(listOf(row.ctoId to payment))
                assertSoftly {
                    human.life shouldBe life
                    human.manaPool.getAmountOfColor(MagicColor.BLACK) shouldBe blackLeft
                    human.manaPool.getAmountOfColor(MagicColor.BLUE) shouldBe 1
                    human.manaPool.totalMana() shouldBe blackLeft + 1
                }
            }
        }

        session("cancelling the payment choice keeps the mana and life", puzzle = puzzle(withKrrik), fullControl = true) {
            activateMana("Swamp").shouldBeTrue()
            after { activateMana("Blood Celebrant", selectedColor = ManaColor.Blue_afc9).shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            cancelAction()
            assertSoftly {
                human.life shouldBe 20
                human.manaPool.getAmountOfColor(MagicColor.BLACK) shouldBe 1
                human.manaPool.totalMana() shouldBe 1
            }
            manaOffers() shouldContain human.battlefield.iid("Blood Celebrant")
        }

        session("two life cannot pay both the symbol and the printed life", puzzle = puzzle(withKrrik, life = 2), fullControl = true) {
            activateMana("Swamp").shouldBeTrue()
            val request =
                after {
                    activateMana(
                        "Blood Celebrant",
                        selectedColor = ManaColor.Blue_afc9,
                    ).shouldBeTrue()
                }.expectOneCastingTimeOptionsReq()
            val lifeFor = { asked: CastingTimeOptionsReq ->
                listOf(asked.castingTimeOptionReqList.single().ctoId to ManaColor.Phyrexian_afc9)
            }
            // An unpayable answer is asked once more; the same answer again goes on to payment, which refuses it.
            val again = after { respondToManaTypeChoices(lifeFor(request)) }.expectOneCastingTimeOptionsReq()
            respondToManaTypeChoices(lifeFor(again))
            assertSoftly {
                human.life shouldBe 2
                human.manaPool.getAmountOfColor(MagicColor.BLACK) shouldBe 1
                human.manaPool.totalMana() shouldBe 1
            }
        }

        // The cost that follows the symbol is asked after the life answer. Backing out there must give everything back.
        for ((source, card, zone) in listOf(
            Triple("Bog Witch", "Island", ZoneType.Hand),
            Triple("Transmogrant Altar", "Grizzly Bears", ZoneType.Battlefield),
        )) {
            for (declined in listOf(true, false)) {
                session(
                    "$source under K'rrik, black symbol answered with life, its other cost ${if (declined) "declined" else "paid"}",
                    puzzle = puzzle("$source;K'rrik, Son of Yawgmoth;Grizzly Bears") + "\nhumanhand=Island;Plains",
                    fullControl = true,
                ) {
                    val request = after { activateMana(source).shouldBeTrue() }.expectOneCastingTimeOptionsReq()
                    respondToManaTypeChoices(listOf(request.castingTimeOptionReqList.single().ctoId to ManaColor.Phyrexian_afc9))
                    val cost = human.getZone(zone).cards.single { it.name == card }
                    human.life shouldBe 20
                    if (declined) {
                        cancelAction()
                    } else if (zone == ZoneType.Hand) {
                        respondToSelectN(listOf(human.hand.iid(card)))
                    } else {
                        respondToEffectCost(listOf(human.battlefield.iid(card)))
                    }
                    assertSoftly {
                        human.life shouldBe if (declined) 20 else 18
                        human.manaPool.totalMana() shouldBe if (declined) 0 else 3
                        human.battlefield.card(source).isTapped shouldBe !declined
                        human.getZone(zone).cards.contains(cost) shouldBe declined
                    }
                }
            }
        }

        session(
            "without K'rrik the ability takes black mana and 1 life, unasked",
            puzzle = puzzle("Blood Celebrant;Swamp"),
            fullControl = true,
        ) {
            activateMana("Swamp").shouldBeTrue()
            after { activateMana("Blood Celebrant", selectedColor = ManaColor.Blue_afc9).shouldBeTrue() }.expectNoCastingTimeOptionsReq()
            assertSoftly {
                human.life shouldBe 19
                human.manaPool.getAmountOfColor(MagicColor.BLUE) shouldBe 1
                human.manaPool.totalMana() shouldBe 1
            }
        }
    })

private fun MatchFlowHarness.manaOffers(): List<Int> =
    allMessages
        .last { it.hasActionsAvailableReq() }
        .actionsAvailableReq.actionsList
        .filter { it.actionType == ActionType.ActivateMana }
        .map { it.instanceId }

package leyline.session.costs

import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.FailureReason
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class HybridPhyrexianManaCostInteractionTest :
    SessionTest({
        val ajani = "Ajani, Sleeper Agent"
        val nahiri = "Nahiri, the Unforgiving"
        val green = ManaColor.Green_afc9
        val white = ManaColor.White_afc9
        val lifePayment = ManaColor.Phyrexian_afc9

        fun puzzle(
            hand: String = ajani,
            battlefield: String = "Forest;Forest;Plains",
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$hand
            humanbattlefield=$battlefield
            humanlibrary=Forest
            ailibrary=Forest
            """.trimIndent()

        // protocol: CastingTimeOptionsReq.mana-type-rows
        for (choice in listOf(green, white, lifePayment)) {
            session(
                "Ajani pays its hybrid Phyrexian symbol with $choice",
                puzzle = puzzle(battlefield = "Forest;Forest;Plains;Plains;Wastes"),
            ) {
                activateMana("Wastes").shouldBeTrue()
                val cast = after { castSpellByName(ajani).shouldBeTrue() }
                val request = cast.expectOneCastingTimeOptionsReq()
                val row = request.castingTimeOptionReqList.single()
                val message = cast.messages.single { it.hasCastingTimeOptionsReq() }
                assertSoftly {
                    message.prompt.promptId shouldBe 23
                    message.allowCancel shouldBe AllowCancel.Abort
                    row.castingTimeOptionType shouldBe CastingTimeOptionType.ManaType
                    row.isRequired.shouldBeTrue()
                    row.selectManaTypeReq.manaColorsList shouldBe listOf(green, white, lifePayment)
                    human.life shouldBe 20
                }
                respondToManaTypeChoices(listOf(row.ctoId to choice))
                passUntilResolved()
                assertSoftly {
                    human.battlefield.card(ajani).getCounters(CounterEnumType.LOYALTY) shouldBe if (choice == lifePayment) 2 else 4
                    human.life shouldBe if (choice == lifePayment) 18 else 20
                    val tapped = human.getCardsIn(ZoneType.Battlefield).filter { it.isTapped }
                    tapped.count { it.name == "Forest" } shouldBe if (choice == green) 2 else 1
                    tapped.count { it.name == "Plains" } shouldBe if (choice == white) 2 else 1
                    human.manaPool.totalMana() shouldBe 0
                }
            }
        }

        session(
            "Ajani's life choice leaves convoke to pay only green and generic",
            puzzle =
                puzzle(
                    battlefield = "Invasion of Segovia|Transformed;Grizzly Bears;Llanowar Elves;Plains;Wastes",
                ),
        ) {
            val row =
                after { castSpellByName(ajani).shouldBeTrue() }
                    .expectOneCastingTimeOptionsReq()
                    .castingTimeOptionReqList
                    .single()
            after { respondToManaTypeChoices(listOf(row.ctoId to lifePayment)) }.expectOnePayCostsReq()
            after { respondToMakePayment(human.battlefield.iid("Grizzly Bears")) }.expectOnePayCostsReq()
            after { respondToMakePayment(human.battlefield.iid("Llanowar Elves")) }.expectOnePayCostsReq()
            respondToPaymentDone()
            passUntilResolved()
            assertSoftly {
                human.life shouldBe 18
                human.battlefield.card(ajani).getCounters(CounterEnumType.LOYALTY) shouldBe 2
                human.battlefield.card("Grizzly Bears").isTapped shouldBe true
                human.battlefield.card("Llanowar Elves").isTapped shouldBe true
                human.battlefield.card("Plains").isTapped shouldBe true
                human.battlefield.card("Wastes").isTapped shouldBe false
            }
        }

        val vraska = "Vraska, Betrayal's Sting"
        session(
            "K'rrik does not take Vraska's Phyrexian life choice after Aang reduces the ordinary black symbol",
            puzzle = puzzle(hand = vraska, battlefield = "K'rrik, Son of Yawgmoth;Avatar Aang|Transformed"),
        ) {
            val row =
                after { castSpellByName(vraska).shouldBeTrue() }
                    .expectOneCastingTimeOptionsReq()
                    .castingTimeOptionReqList
                    .single()
            row.selectManaTypeReq.manaColorsList shouldBe listOf(lifePayment, ManaColor.Black_afc9)
            respondToManaTypeChoices(listOf(row.ctoId to lifePayment))
            passUntilResolved()
            assertSoftly {
                human.life shouldBe 18
                human.battlefield.card(vraska).getCounters(CounterEnumType.LOYALTY) shouldBe 4
            }
        }

        session("unpayable colored Ajani answer is refused and a life retry resolves", puzzle = puzzle()) {
            val request = after { castSpellByName(ajani).shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            val row = request.castingTimeOptionReqList.single()
            val refused = after { respondToManaTypeChoices(listOf(row.ctoId to white)) }
            val retry = refused.expectOneCastingTimeOptionsReq().castingTimeOptionReqList.single()
            assertSoftly {
                refused.messages.filter { it.hasIllegalRequestMessage() }.map { it.illegalRequestMessage.reason } shouldBe
                    listOf(FailureReason.UnpayableCost)
                retry.selectManaTypeReq.manaColorsList shouldBe row.selectManaTypeReq.manaColorsList
                human.life shouldBe 20
                human.getCardsIn(ZoneType.Battlefield).none { it.isTapped }.shouldBeTrue()
            }
            respondToManaTypeChoices(listOf(retry.ctoId to lifePayment))
            passUntilResolved()
            human.life shouldBe 18
            human.battlefield.card(ajani).getCounters(CounterEnumType.LOYALTY) shouldBe 2
        }

        session("aborting Ajani's mana choice leaves the card and resources intact", puzzle = puzzle()) {
            after { castSpellByName(ajani).shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            cancelAction()
            assertSoftly {
                human.hand.card(ajani).name shouldBe ajani
                human.life shouldBe 20
                human.getCardsIn(ZoneType.Battlefield).none { it.isTapped }.shouldBeTrue()
                game().stack.isEmpty.shouldBeTrue()
            }
            after { castSpellByName(ajani).shouldBeTrue() }.expectOneCastingTimeOptionsReq()
        }

        session(
            "Nahiri's hybrid Phyrexian row puts red before white",
            puzzle = puzzle(hand = nahiri, battlefield = "Mountain;Mountain;Plains;Plains"),
        ) {
            val request = after { castSpellByName(nahiri).shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            val row = request.castingTimeOptionReqList.single()
            row.selectManaTypeReq.manaColorsList shouldBe listOf(ManaColor.Red_afc9, white, lifePayment)
        }
    })

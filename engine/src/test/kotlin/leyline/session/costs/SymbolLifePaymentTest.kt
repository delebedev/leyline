package leyline.session.costs

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/** Life that answers a black symbol under K'rrik, together with the other costs of the spell or ability. */
class SymbolLifePaymentTest :
    SessionTest({
        val krrik = "K'rrik, Son of Yawgmoth"

        fun puzzle(
            hand: String,
            battlefield: String,
            life: Int = 20,
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=$life
            AILife=20
            humanhand=$hand
            humanbattlefield=$battlefield
            humanlibrary=Forest
            ailibrary=Forest
            """.trimIndent()

        session(
            "a life answer that leaves too little for the ability's printed life is refused before any is paid",
            puzzle = puzzle(hand = "", battlefield = "$krrik;Erebos, God of the Dead;Swamp", life = 3),
        ) {
            val request = after { activateAbility("Erebos, God of the Dead").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            val again =
                after {
                    respondToManaTypeChoices(listOf(request.castingTimeOptionReqList.single().ctoId to ManaColor.Phyrexian_afc9))
                }.expectOneCastingTimeOptionsReq()
            respondToManaTypeChoices(listOf(again.castingTimeOptionReqList.single().ctoId to ManaColor.Phyrexian_afc9))
            assertSoftly {
                human.life shouldBe 3
                human.battlefield.card("Swamp").isTapped shouldBe false
                human.getZone(ZoneType.Hand).cards.size shouldBe 0
                game().stack.isEmpty shouldBe true
            }
        }

        session(
            "life another card adds to a spell counts against its life answer",
            puzzle =
                puzzle(hand = "Doom Blade", battlefield = "$krrik;Swamp", life = 4) +
                    "\naibattlefield=Terror of the Peaks",
        ) {
            val request = after { castSpellByName("Doom Blade").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            respondToManaTypeChoices(listOf(request.castingTimeOptionReqList.single().ctoId to ManaColor.Phyrexian_afc9))
            selectTargets(listOf(ai.battlefield.iid("Terror of the Peaks")))
            assertSoftly {
                human.life shouldBe 4
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContain "Doom Blade"
                human.battlefield.card("Swamp").isTapped shouldBe false
            }
        }

        for (declined in listOf(true, false)) {
            session(
                "a spell's black symbol answered with life, its sacrifice ${if (declined) "declined" else "paid"}",
                puzzle = puzzle(hand = "Bone Splinters", battlefield = "$krrik;Grizzly Bears") + "\naibattlefield=Hill Giant",
            ) {
                val request = after { castSpellByName("Bone Splinters").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
                respondToManaTypeChoices(listOf(request.castingTimeOptionReqList.single().ctoId to ManaColor.Phyrexian_afc9))
                selectTargets(listOf(ai.battlefield.iid("Hill Giant")))
                human.life shouldBe 20
                if (declined) {
                    cancelAction()
                } else {
                    respondToEffectCost(listOf(human.battlefield.iid("Grizzly Bears")))
                    passUntilResolved()
                }
                assertSoftly {
                    human.life shouldBe if (declined) 20 else 18
                    human.getZone(ZoneType.Battlefield).cards.any { it.name == "Grizzly Bears" } shouldBe declined
                    ai.getZone(ZoneType.Battlefield).cards.any { it.name == "Hill Giant" } shouldBe declined
                    human.getZone(ZoneType.Hand).cards.any { it.name == "Bone Splinters" } shouldBe declined
                }
            }
        }

        session(
            "life lost to the mana source stops the payment before the sacrifice",
            puzzle = puzzle(hand = "Altar's Reap", battlefield = "$krrik;Grizzly Bears;Mana Confluence", life = 2),
        ) {
            val request = after { castSpellByName("Altar's Reap").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            respondToManaTypeChoices(listOf(request.castingTimeOptionReqList.single().ctoId to ManaColor.Phyrexian_afc9))
            assertSoftly {
                allMessages.any { it.hasPayCostsReq() } shouldBe false
                human.battlefield.card("Grizzly Bears")
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContain "Altar's Reap"
                game().stack.isEmpty shouldBe true
            }
        }

        for ((source, paid) in listOf("Abyssal Hunter" to 2, "Erebos, God of the Dead" to 4)) {
            session(
                "Verrak counts all $paid life paid to activate $source",
                puzzle =
                    puzzle(hand = "", battlefield = "$krrik;Verrak, Warped Sengir;$source;Swamp") +
                        "\naibattlefield=Hill Giant",
            ) {
                val request = after { activateAbility(source).shouldBeTrue() }.expectOneCastingTimeOptionsReq()
                respondToManaTypeChoices(listOf(request.castingTimeOptionReqList.single().ctoId to ManaColor.Phyrexian_afc9))
                if (source == "Abyssal Hunter") selectTargets(listOf(ai.battlefield.iid("Hill Giant")))
                // The harness accepts Verrak's offer to pay that much life again.
                human.life shouldBe 20 - 2 * paid
            }
        }
    })

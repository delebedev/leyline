package leyline.session.costs

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class PhyrexianManaCostInteractionTest :
    SessionTest({
        val krrik = "K'rrik, Son of Yawgmoth"

        fun puzzle(
            hand: String = krrik,
            battlefield: String = "Swamp;Swamp;Swamp;Swamp;Swamp;Swamp;Swamp",
            life: Int = 20,
            command: String = "",
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=$life
            AILife=20
            humanhand=$hand
            humanbattlefield=$battlefield
            humancommand=$command
            humanlibrary=Forest
            ailibrary=Forest
            """.trimIndent()

        // Deathrite Shaman costs {B/G}; K'rrik lets its black half be paid with 2 life.
        for ((lands, life) in listOf("" to 18, "Swamp" to 20)) {
            session(
                "a black hybrid symbol under K'rrik is offered and paid with life only without a land for it: [$lands]",
                puzzle = puzzle(hand = "Deathrite Shaman", battlefield = listOf(krrik, lands).filter { it.isNotEmpty() }.joinToString(";")),
            ) {
                val shaman = human.hand.iid("Deathrite Shaman")
                allMessages
                    .lastOrNull { it.hasActionsAvailableReq() }
                    ?.actionsAvailableReq
                    ?.actionsList
                    .orEmpty()
                    .map { it.actionType to it.instanceId } shouldContain (ActionType.Cast to shaman)
                castSpellByName("Deathrite Shaman").shouldBeTrue()
                passUntilResolved()
                assertSoftly {
                    human.battlefield.card("Deathrite Shaman")
                    human.life shouldBe life
                    human.getZone(ZoneType.Battlefield).cards.count { it.isLand && !it.isTapped } shouldBe 0
                }
            }
        }

        session(
            "flashback black mana offers life payment on the selected alternate cost",
            puzzle =
                puzzle(hand = "Ornithopter", battlefield = "$krrik;Mountain") +
                    "\nhumangraveyard=Lingering Souls",
        ) {
            val request = after { castFromGraveyard("Lingering Souls").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            val mana = request.castingTimeOptionReqList.filter { it.hasSelectManaTypeReq() }
            mana.size shouldBe 1
            respondToManaTypeChoices(mana.map { it.ctoId to ManaColor.Phyrexian_afc9 })
            passUntilResolved()
            assertSoftly {
                human.life shouldBe 18
                human.getZone(ZoneType.Exile).cards.map { it.name } shouldContain "Lingering Souls"
                human.getZone(ZoneType.Battlefield).cards.count { it.isToken } shouldBe 2
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 1
            }
            castSpellByName("Ornithopter").shouldBeTrue()
            passUntilResolved()
            human.getZone(ZoneType.Battlefield).cards.map { it.name } shouldContain "Ornithopter"
        }

        session(
            "cancelled flashback mana choice preserves the graveyard and resources",
            puzzle =
                puzzle(hand = "Ornithopter", battlefield = "$krrik;Mountain") +
                    "\nhumangraveyard=Lingering Souls",
        ) {
            after { castFromGraveyard("Lingering Souls").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            cancelAction()
            assertSoftly {
                human.life shouldBe 20
                human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContain "Lingering Souls"
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
                game().stack.isEmpty shouldBe true
            }
            castSpellByName("Ornithopter").shouldBeTrue()
            passUntilResolved()
        }

        session(
            "failed flashback mana choice restores the graveyard without paying life",
            puzzle =
                puzzle(hand = "Ornithopter", battlefield = "$krrik;Mountain") +
                    "\nhumangraveyard=Lingering Souls",
        ) {
            val request = after { castFromGraveyard("Lingering Souls").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            val mana = request.castingTimeOptionReqList.filter { it.hasSelectManaTypeReq() }
            // The unpayable answer is asked once more; the same answer again goes on to payment.
            val again = after { respondToManaTypeChoices(mana.map { it.ctoId to ManaColor.Black_afc9 }) }.expectOneCastingTimeOptionsReq()
            respondToManaTypeChoices(again.castingTimeOptionReqList.map { it.ctoId to ManaColor.Black_afc9 })
            assertSoftly {
                human.life shouldBe 20
                human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContain "Lingering Souls"
                human.getZone(ZoneType.Exile).size() shouldBe 0
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
                game().stack.isEmpty shouldBe true
            }
            castSpellByName("Ornithopter").shouldBeTrue()
            passUntilResolved()
        }

        listOf(ManaColor.Phyrexian_afc9, ManaColor.Black_afc9).forEach { color ->
            session(
                "escape $color selection commits only a fully payable cost",
                puzzle =
                    puzzle(hand = "Ornithopter", battlefield = "$krrik;Mountain;Mountain;Mountain") +
                        "\nhumangraveyard=Cling to Dust;Forest;Forest;Forest;Forest;Forest\naigraveyard=Grizzly Bears",
            ) {
                val request = after { castFromGraveyard("Cling to Dust").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
                val mana = request.castingTimeOptionReqList.filter { it.hasSelectManaTypeReq() }
                val answered = after { respondToManaTypeChoices(mana.map { it.ctoId to color }) }
                if (color == ManaColor.Black_afc9) {
                    // Unpayable: asked once more, and the same answer again goes on to payment.
                    val again = answered.expectOneCastingTimeOptionsReq()
                    respondToManaTypeChoices(again.castingTimeOptionReqList.map { it.ctoId to color })
                }
                selectTargets(listOf(bridge.instanceId(ai.getZone(ZoneType.Graveyard).cards.first())))
                if (color == ManaColor.Phyrexian_afc9) {
                    val cost = allMessages.last { it.hasPayCostsReq() }.payCostsReq
                    respondToEffectCost(cost.effectCostReq.costSelection.idsList)
                    passUntilResolved()
                } else {
                    allMessages.any { it.hasPayCostsReq() } shouldBe false
                }
                assertSoftly {
                    if (color == ManaColor.Phyrexian_afc9) {
                        human.life shouldBe 21
                        human.getZone(ZoneType.Exile).cards.count { it.name == "Forest" } shouldBe 5
                        human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContain "Cling to Dust"
                        ai.getZone(ZoneType.Exile).cards.map { it.name } shouldContain "Grizzly Bears"
                        human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 3
                    } else {
                        human.life shouldBe 20
                        human
                            .getZone(ZoneType.Graveyard)
                            .cards
                            .map { it.name }
                            .sorted() shouldBe
                            listOf("Cling to Dust", "Forest", "Forest", "Forest", "Forest", "Forest")
                        human.getZone(ZoneType.Exile).size() shouldBe 0
                        ai.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContain "Grizzly Bears"
                        human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
                    }
                    game().stack.isEmpty shouldBe true
                }
                castSpellByName("Ornithopter").shouldBeTrue()
                passUntilResolved()
            }
        }

        session(
            "free black cast offers no life payment and spends no resources",
            puzzle = puzzle(hand = "Phyrexian Obliterator;Ornithopter", battlefield = "$krrik;Omniscience"),
        ) {
            // Omniscience's free cast is offered beside the paid cast; take the free one.
            val obliterator = human.hand.iid("Phyrexian Obliterator")
            val free =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.actionType == ActionType.Cast && it.instanceId == obliterator && it.alternativeGrpId != 0 }
            after { submitAction(free) }.expectNoCastingTimeOptionsReq()
            passUntilResolved()
            assertSoftly {
                human.life shouldBe 20
                human.getZone(ZoneType.Battlefield).cards.map { it.name } shouldContain "Phyrexian Obliterator"
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
            }
            castSpellByName("Ornithopter").shouldBeTrue()
            passUntilResolved()
        }

        session(
            "retrace life choices retain one required discard without a second optional modal",
            puzzle =
                puzzle(hand = "Forest;Ornithopter", battlefield = "$krrik;Mountain") +
                    "\nhumangraveyard=Syphon Life",
        ) {
            val request = after { castFromGraveyard("Syphon Life").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            val mana = request.castingTimeOptionReqList.filter { it.hasSelectManaTypeReq() }
            mana.size shouldBe 2
            after { respondToManaTypeChoices(mana.map { it.ctoId to ManaColor.Phyrexian_afc9 }) }
                .expectNoCastingTimeOptionsReq()
            selectTargets(listOf(2))
            val discard = lastSelectNReq()
            discard.minSel shouldBe 0
            discard.maxSel shouldBe 1
            respondToSelectN(discard.idsList)
            passUntilResolved()
            assertSoftly {
                human.life shouldBe 18
                ai.life shouldBe 18
                human
                    .getZone(ZoneType.Graveyard)
                    .cards
                    .map { it.name }
                    .sorted() shouldBe listOf("Forest", "Syphon Life")
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldBe listOf("Ornithopter")
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 1
            }
            castSpellByName("Ornithopter").shouldBeTrue()
            passUntilResolved()
        }

        session(
            "accepted black kicker offers life choices for the complete cost",
            puzzle = puzzle(hand = "Duskwalker", battlefield = "$krrik;Mountain;Mountain;Mountain"),
        ) {
            val first = after { castSpellByName("Duskwalker").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            val kicker = first.castingTimeOptionReqList.first { it.castingTimeOptionType == CastingTimeOptionType.Kicker }
            respondToOptionalCost(kicker.ctoId)
            val mana = lastCastingTimeOptionsReq().castingTimeOptionReqList.filter { it.hasSelectManaTypeReq() }
            mana.size shouldBe 2
            respondToManaTypeChoices(mana.map { it.ctoId to ManaColor.Phyrexian_afc9 })
            passUntilResolved()
            val walker = human.getZone(ZoneType.Battlefield).cards.first { it.name == "Duskwalker" }
            assertSoftly {
                human.life shouldBe 16
                walker.netPower shouldBe 3
                walker.netToughness shouldBe 3
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 3
            }
        }

        session(
            "declined black kicker offers only the base life payment",
            puzzle = puzzle(hand = "Duskwalker", battlefield = "$krrik;Mountain;Mountain;Mountain"),
        ) {
            after { castSpellByName("Duskwalker").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            respondToOptionalCost(0)
            val mana = lastCastingTimeOptionsReq().castingTimeOptionReqList.filter { it.hasSelectManaTypeReq() }
            mana.size shouldBe 1
            respondToManaTypeChoices(mana.map { it.ctoId to ManaColor.Phyrexian_afc9 })
            passUntilResolved()
            assertSoftly {
                human.life shouldBe 18
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.name == "Duskwalker" }
                    .netPower shouldBe 1
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
            }
        }

        session(
            "kicker life and mana choices preserve the complete cost",
            puzzle = puzzle(hand = "Duskwalker", battlefield = "$krrik;Mountain;Mountain;Mountain;Swamp"),
        ) {
            val optional = after { castSpellByName("Duskwalker").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            respondToOptionalCost(
                optional.castingTimeOptionReqList.first { it.castingTimeOptionType == CastingTimeOptionType.Kicker }.ctoId,
            )
            val mana = lastCastingTimeOptionsReq().castingTimeOptionReqList.filter { it.hasSelectManaTypeReq() }
            respondToManaTypeChoices(listOf(mana[0].ctoId to ManaColor.Phyrexian_afc9, mana[1].ctoId to ManaColor.Black_afc9))
            passUntilResolved()
            assertSoftly {
                human.life shouldBe 18
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.name == "Duskwalker" }
                    .netPower shouldBe 3
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 4
            }
        }

        session(
            "unaffordable kicker life choice pays neither life nor mana",
            puzzle = puzzle(hand = "Duskwalker", battlefield = "$krrik;Mountain;Mountain;Mountain", life = 3),
        ) {
            val optional = after { castSpellByName("Duskwalker").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            respondToOptionalCost(
                optional.castingTimeOptionReqList.first { it.castingTimeOptionType == CastingTimeOptionType.Kicker }.ctoId,
            )
            val mana = lastCastingTimeOptionsReq().castingTimeOptionReqList.filter { it.hasSelectManaTypeReq() }
            respondToManaTypeChoices(mana.map { it.ctoId to ManaColor.Phyrexian_afc9 })
            assertSoftly {
                human.life shouldBe 3
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContain "Duskwalker"
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
            }
        }

        session(
            "cancelled kicker payment does not retain the optional selection",
            puzzle = puzzle(hand = "Duskwalker", battlefield = "$krrik;Mountain;Mountain;Mountain"),
        ) {
            val optional = after { castSpellByName("Duskwalker").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            respondToOptionalCost(
                optional.castingTimeOptionReqList.first { it.castingTimeOptionType == CastingTimeOptionType.Kicker }.ctoId,
            )
            cancelAction()
            assertSoftly {
                human.life shouldBe 20
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContain "Duskwalker"
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
            }
            after { castSpellByName("Duskwalker").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            respondToOptionalCost(0)
            val mana = lastCastingTimeOptionsReq().castingTimeOptionReqList.filter { it.hasSelectManaTypeReq() }
            mana.size shouldBe 1
            respondToManaTypeChoices(mana.map { it.ctoId to ManaColor.Phyrexian_afc9 })
            passUntilResolved()
            assertSoftly {
                human.life shouldBe 18
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.name == "Duskwalker" }
                    .netPower shouldBe 1
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
            }
        }

        session(
            "black kicker adds a life choice to a spell with no base black symbol",
            puzzle = puzzle(hand = "Benalish Sleeper", battlefield = "$krrik;Plains;Plains"),
        ) {
            val optional = after { castSpellByName("Benalish Sleeper").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            respondToOptionalCost(
                optional.castingTimeOptionReqList.first { it.castingTimeOptionType == CastingTimeOptionType.Kicker }.ctoId,
            )
            val mana = lastCastingTimeOptionsReq().castingTimeOptionReqList.filter { it.hasSelectManaTypeReq() }
            mana.size shouldBe 1
            respondToManaTypeChoices(mana.map { it.ctoId to ManaColor.Phyrexian_afc9 })
            passUntil(maxPasses = 8) { allMessages.any { it.hasSelectNReq() } }.shouldBeTrue()
            respondToSelectN(listOf(human.battlefield.iid("Benalish Sleeper")))
            passUntilResolved()
            assertSoftly {
                human.life shouldBe 18
                human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContain "Benalish Sleeper"
                human.getZone(ZoneType.Battlefield).cards.map { it.name } shouldContain krrik
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 2
            }
        }

        session("intrinsic phyrexian choices spend selected life despite available mana", puzzle = puzzle()) {
            val request = after { castSpellByName(krrik).shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            request.castingTimeOptionReqList.map { it.selectManaTypeReq.manaColorsList } shouldBe
                List(3) { listOf(ManaColor.Phyrexian_afc9, ManaColor.Black_afc9) }
            respondToManaTypeChoices(listOf(2 to ManaColor.Phyrexian_afc9, 3 to ManaColor.Black_afc9, 4 to ManaColor.Phyrexian_afc9))
            assertSoftly {
                human.life shouldBe 16
                human.getZone(ZoneType.Battlefield).cards.map { it.name } shouldContain krrik
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 5
            }
        }

        session(
            "selected mana does not fall back to life when sources cannot pay",
            puzzle = puzzle(battlefield = "Swamp;Swamp;Swamp;Swamp"),
        ) {
            after { castSpellByName(krrik).shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            respondToManaTypeChoices(listOf(2 to ManaColor.Black_afc9, 3 to ManaColor.Black_afc9, 4 to ManaColor.Black_afc9))
            human.life shouldBe 20
            human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
        }

        session(
            "failed remaining mana does not commit selected life",
            puzzle = puzzle(battlefield = "Swamp;Swamp;Swamp;Swamp"),
        ) {
            after { castSpellByName(krrik).shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            respondToManaTypeChoices(listOf(2 to ManaColor.Phyrexian_afc9, 3 to ManaColor.Black_afc9, 4 to ManaColor.Black_afc9))
            assertSoftly {
                human.life shouldBe 20
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContain krrik
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
            }
        }

        session("unaffordable life answer leaves life and mana unchanged", puzzle = puzzle(life = 5)) {
            after { castSpellByName(krrik).shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            respondToManaTypeChoices(listOf(2 to ManaColor.Phyrexian_afc9, 3 to ManaColor.Phyrexian_afc9, 4 to ManaColor.Phyrexian_afc9))
            assertSoftly {
                human.life shouldBe 5
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContain krrik
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
            }
        }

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

        session("unoffered color and incomplete life answer keep the exact choice usable", puzzle = puzzle()) {
            val request = after { castSpellByName(krrik).shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            respondToManaTypeChoices(listOf(2 to ManaColor.Green_afc9, 3 to ManaColor.Black_afc9, 4 to ManaColor.Black_afc9))
            lastCastingTimeOptionsReq() shouldBe request
            respondToManaTypeChoices(listOf(2 to ManaColor.Phyrexian_afc9))
            lastCastingTimeOptionsReq() shouldBe request
            human.life shouldBe 20
            respondToManaTypeChoices(listOf(2 to ManaColor.Phyrexian_afc9, 3 to ManaColor.Black_afc9, 4 to ManaColor.Phyrexian_afc9))
            human.life shouldBe 16
        }

        listOf(ManaColor.Phyrexian_afc9, ManaColor.Red_afc9).forEach { color ->
            session(
                "activated phyrexian ability pays the selected $color with a source available",
                puzzle = puzzle(hand = "", battlefield = "Immolating Souleater;Mountain"),
            ) {
                val request = after { activateAbility("Immolating Souleater").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
                request.castingTimeOptionReqList.map { it.selectManaTypeReq.manaColorsList } shouldBe
                    listOf(listOf(ManaColor.Phyrexian_afc9, ManaColor.Red_afc9))
                respondToManaTypeChoices(request.castingTimeOptionReqList.map { it.ctoId to color })
                passUntilResolved()
                val paidLife = color == ManaColor.Phyrexian_afc9
                assertSoftly {
                    human.life shouldBe if (paidLife) 18 else 20
                    human.battlefield
                        .card("Mountain")
                        .isTapped shouldBe !paidLife
                    human.battlefield
                        .card("Immolating Souleater")
                        .netPower shouldBe 2
                }
            }
        }

        session(
            "granted black payment chooses life for an activated ability with a source available",
            puzzle = puzzle(hand = "", battlefield = "$krrik;Drudge Skeletons;Swamp"),
        ) {
            val request = after { activateAbility("Drudge Skeletons").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            request.castingTimeOptionReqList.map { it.selectManaTypeReq.manaColorsList } shouldBe
                listOf(listOf(ManaColor.Phyrexian_afc9, ManaColor.Black_afc9))
            respondToManaTypeChoices(request.castingTimeOptionReqList.map { it.ctoId to ManaColor.Phyrexian_afc9 })
            passUntilResolved()
            assertSoftly {
                human.life shouldBe 18
                human.battlefield
                    .card("Swamp")
                    .isTapped shouldBe false
                human.battlefield
                    .card("Drudge Skeletons")
                    .shieldCount shouldBe 1
            }
        }

        session(
            "granted black payment offers and pays black costs with life when no mana is available",
            puzzleFile = "data/puzzles/phyrexian-mana-granted-black-no-mana.pzl",
        ) {
            val offered = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList
            assertSoftly {
                offered.any { it.actionType == ActionType.Cast && it.instanceId == human.hand.iid("Duress") } shouldBe true
                offered.any {
                    it.actionType == ActionType.Activate_add3 && it.instanceId == human.battlefield.iid("Drudge Skeletons")
                } shouldBe true
                offered.any { it.actionType == ActionType.Cast && it.instanceId == human.hand.iid("Vampire Nighthawk") } shouldBe false
            }

            val activation = after { activateAbility("Drudge Skeletons").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            respondToManaTypeChoices(activation.castingTimeOptionReqList.map { it.ctoId to ManaColor.Phyrexian_afc9 })
            passUntilResolved()
            val cast = after { castSpellByName("Duress").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            respondToManaTypeChoices(cast.castingTimeOptionReqList.map { it.ctoId to ManaColor.Phyrexian_afc9 })
            selectTargets(listOf(OPPONENT_SEAT))
            passUntilResolved()
            // Duress reveals a hand with no noncreature, nonland card to choose.
            respondToSelectN(emptyList())
            passUntilResolved()
            assertSoftly {
                human.life shouldBe 16
                human.battlefield
                    .card("Drudge Skeletons")
                    .shieldCount shouldBe 1
                human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContain "Duress"
            }
        }

        session(
            "granted black payment offers a mixed cost whose generic part only mana can pay",
            puzzle = puzzle(hand = "Vampire Nighthawk", battlefield = "$krrik;Swamp"),
        ) {
            allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.any {
                it.actionType == ActionType.Cast && it.instanceId == human.hand.iid("Vampire Nighthawk")
            } shouldBe true
            val request = after { castSpellByName("Vampire Nighthawk").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            respondToManaTypeChoices(request.castingTimeOptionReqList.map { it.ctoId to ManaColor.Phyrexian_afc9 })
            passUntilResolved()
            assertSoftly {
                human.life shouldBe 16
                human.battlefield
                    .card("Swamp")
                    .isTapped shouldBe true
                human.getZone(ZoneType.Battlefield).cards.map { it.name } shouldContain "Vampire Nighthawk"
            }
        }

        session(
            "cancelled activated phyrexian choice spends neither life nor mana",
            puzzle = puzzle(hand = "", battlefield = "Immolating Souleater;Mountain"),
        ) {
            after { activateAbility("Immolating Souleater").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            cancelAction()
            assertSoftly {
                human.life shouldBe 20
                human.battlefield
                    .card("Mountain")
                    .isTapped shouldBe false
                game().stack.isEmpty shouldBe true
            }
            after { activateAbility("Immolating Souleater").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
        }

        session("cancelled life choice keeps the card and life", puzzle = puzzle()) {
            after { castSpellByName(krrik).shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            cancelAction()
            human.life shouldBe 20
            human.getZone(ZoneType.Hand).cards.map { it.name } shouldContain krrik
        }

        session(
            "granted black payment chooses life for a nonphyrexian spell",
            puzzle = puzzle(hand = "Phyrexian Obliterator", battlefield = "$krrik;Swamp;Swamp;Swamp;Swamp"),
        ) {
            after { castSpellByName("Phyrexian Obliterator").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            respondToManaTypeChoices(
                listOf(
                    2 to ManaColor.Phyrexian_afc9,
                    3 to ManaColor.Black_afc9,
                    4 to ManaColor.Phyrexian_afc9,
                    5 to ManaColor.Black_afc9,
                ),
            )
            assertSoftly {
                human.life shouldBe 16
                human.getZone(ZoneType.Battlefield).cards.map { it.name } shouldContain "Phyrexian Obliterator"
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 2
            }
        }

        session(
            "commander tax stays payable as mana when all phyrexian symbols use life",
            puzzle = puzzle(hand = "", command = "$krrik|IsCommander|CommanderCast:1"),
        ) {
            val request = after { castSpellByName(krrik, ZoneType.Command).shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            request.castingTimeOptionReqList
                .first()
                .manaCostList
                .first { it.colorList == listOf(ManaColor.Generic) }
                .count shouldBe 6
            respondToManaTypeChoices(listOf(2 to ManaColor.Phyrexian_afc9, 3 to ManaColor.Phyrexian_afc9, 4 to ManaColor.Phyrexian_afc9))
            assertSoftly {
                human.life shouldBe 14
                human.getZone(ZoneType.Battlefield).cards.map { it.name } shouldContain krrik
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 6
            }
        }
    })

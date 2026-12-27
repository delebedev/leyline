package leyline.mechanics.altcost

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beOnBattlefieldOf
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType

class ConditionalHandCastTest :
    SessionTest({
        fun board(
            spell: String,
            battlefield: String,
            land: String = "Plains",
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$spell;Ornithopter
            humanbattlefield=$battlefield
            aibattlefield=$land;Grizzly Bears
            humanlibrary=Swamp;Swamp;Swamp
            ailibrary=Forest;Forest;Forest
            """

        fun MatchFlowHarness.casts(
            spell: String,
            inactive: Boolean = false,
        ): List<Action> {
            val iid = human.hand.iid(spell)
            val menu = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq
            val offers = if (inactive) menu.inactiveActionsList else menu.actionsList
            return offers.filter { it.actionType == ActionType.Cast && it.instanceId == iid }
        }

        fun MatchFlowHarness.staticRow(spell: String): Int {
            val cards = bridge.cardRepository
            return cards.findGenericAlternativeCostAbilityGrpId(cards.findGrpIdByName(spell)!!)!!
        }

        fun MatchFlowHarness.omniscienceRow(): Int {
            val cards = bridge.cardRepository
            val grant = cards.findGrpIdByName("Omniscience")!!
            return cards
                .findByGrpId(grant)!!
                .abilityIds
                .single()
                .first
        }

        fun Action.mana() = manaCostList.sumOf { it.count }

        fun MatchFlowHarness.spent() = human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped }

        val swamps = "Swamp;Swamp;Swamp;Swamp"
        val hellkite = "$swamps;Manaform Hellkite"
        for (printed in listOf(true, false)) {
            val price = if (printed) 4 else 0
            session(
                "Massacre for $price mana leaves a Dragon Illusion only when paid",
                puzzle = board("Massacre", hellkite),
                fullControl = true,
            ) {
                val row = if (printed) 0 else staticRow("Massacre")
                val cast = casts("Massacre").single { it.alternativeGrpId == row }
                submitAction(cast.toBuilder().clearManaCost().build())
                passUntilResolved()
                val tokens = human.getCardsIn(ZoneType.Battlefield).filter { it.isToken }
                assertSoftly {
                    cast.mana() shouldBe price
                    spent() shouldBe price
                    "Grizzly Bears" should beInGraveyardOf(ai)
                    tokens.map { it.netPower to it.netToughness } shouldBe if (printed) listOf(2 to 2) else emptyList()
                }
            }

            val cost = if (printed) 4 else 2
            session("Baleful Mastery for $cost mana exiles with the selected draw effect", puzzle = board("Baleful Mastery", swamps)) {
                val row = if (printed) 0 else staticRow("Baleful Mastery")
                val cast = casts("Baleful Mastery").single { it.alternativeGrpId == row }
                submitAction(cast.toBuilder().clearManaCost().build())
                selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
                passUntilResolved()
                assertSoftly {
                    cast.mana() shouldBe cost
                    spent() shouldBe cost
                    ai.getCardsIn(ZoneType.Hand).size shouldBe if (printed) 0 else 1
                    ai.getCardsIn(ZoneType.Exile).map { it.name } shouldBe listOf("Grizzly Bears")
                }
            }
        }

        session("without a Plains Massacre costs four", puzzle = board("Massacre", hellkite, "Forest"), fullControl = true) {
            val cast = casts("Massacre").single()
            cast.alternativeGrpId shouldBe 0
            submitAction(cast)
            passUntilResolved()
            spent() shouldBe 4
        }

        session("a single Swamp keeps only the free Massacre active", puzzle = board("Massacre", "Swamp")) {
            val printed = casts("Massacre", inactive = true).single()
            printed.alternativeGrpId shouldBe 0
            printed.mana() shouldBe 4
            val free = casts("Massacre").single()
            free.alternativeGrpId shouldBe staticRow("Massacre")
            submitAction(free)
            passUntilResolved()
            "Grizzly Bears" should beInGraveyardOf(ai)
            spent() shouldBe 0
        }

        session("Omniscience keeps its own offer beside both Massacre costs", puzzle = board("Massacre", "$swamps;Omniscience")) {
            val offers = casts("Massacre")
            offers.map { it.alternativeGrpId } shouldContainExactlyInAnyOrder listOf(0, staticRow("Massacre"), omniscienceRow())
            submitAction(offers.single { it.alternativeGrpId == 0 })
            passUntilResolved()
            spent() shouldBe 4
        }

        session("Evermind has only the granted cast", puzzle = board("Evermind", "Omniscience")) {
            val cast = casts("Evermind").single()
            cast.alternativeGrpId shouldBe omniscienceRow()
            submitAction(cast)
            passUntilResolved()
            "Evermind" should beInGraveyardOf(human)
            human.hand.card("Swamp").name shouldBe "Swamp"
        }

        val asmoran = "Asmoranomardicadaistinaculdacar"
        session(
            "a spell without a printed cost retains the unmarked reply for its only legal price",
            puzzle = board("$asmoran;Forest", "Mountain;The Underworld Cookbook"),
        ) {
            casts(asmoran).size shouldBe 0
            activateAbility("The Underworld Cookbook") shouldBe true
            respondToEffectCost(listOf(human.hand.iid("Forest")))
            passUntil { casts(asmoran).isNotEmpty() } shouldBe true
            val offers = casts(asmoran)
            offers.map { it.alternativeGrpId } shouldContainExactlyInAnyOrder listOf(0, staticRow(asmoran))
            val unmarked = offers.single { it.alternativeGrpId == 0 }
            unmarked.mana() shouldBe 1
            declineNextOptionalAction()
            submitAction(unmarked)
            passUntilResolved()
            assertSoftly {
                asmoran should beOnBattlefieldOf(human)
                spent() shouldBe 1
            }
        }
    })

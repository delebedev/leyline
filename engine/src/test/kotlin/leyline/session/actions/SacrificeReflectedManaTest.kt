package leyline.session.actions

import forge.card.MagicColor
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.bridge.types.StaticChoiceIds
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.ActionType

class SacrificeReflectedManaTest :
    SessionTest({
        fun board(lands: String): String =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Squandered Resources;$lands
            humanlibrary=Plains;Plains
            ailibrary=Mountain;Mountain
            """.trimIndent()

        session("the sacrificed land determines the mana", fullControl = true, puzzle = board("Forest;Plains")) {
            val source = human.battlefield.iid("Squandered Resources")
            val offer =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq
                    .actionsList
                    .single { it.instanceId == source && it.actionType == ActionType.ActivateMana }
            assertSoftly {
                offer.manaPaymentOptionsCount shouldBe 0
                offer.manaSelectionsCount shouldBe 0
                offer.isBatchable shouldBe false
            }
            activateMana("Squandered Resources") shouldBe true
            respondToEffectCost(listOf(human.battlefield.iid("Forest")))
            assertSoftly {
                human.graveyard.card("Forest").name shouldBe "Forest"
                human.battlefield.card("Plains").isTapped shouldBe false
                human.manaPool.getAmountOfColor(MagicColor.GREEN) shouldBe 1
                human.manaPool.totalMana() shouldBe 1
                game().stack.isEmpty shouldBe true
            }
        }

        session(
            "the color choice follows payment and names only the sacrificed land's colors",
            fullControl = true,
            puzzle = board("Temple Garden;Island"),
        ) {
            val green = checkNotNull(StaticChoiceIds.colorIdForMask(MagicColor.GREEN))
            val white = checkNotNull(StaticChoiceIds.colorIdForMask(MagicColor.WHITE))
            activateMana("Squandered Resources") shouldBe true
            val choice = after { respondToEffectCost(listOf(human.battlefield.iid("Temple Garden"))) }.expectOneSelectNReq()
            choice.idsList.shouldContainExactlyInAnyOrder(green, white)
            human.graveyard.card("Temple Garden").name shouldBe "Temple Garden"
            respondToSelectN(listOf(green))
            human.manaPool.getAmountOfColor(MagicColor.GREEN) shouldBe 1
            human.manaPool.totalMana() shouldBe 1
        }

        session("no land to sacrifice means no active offer", fullControl = true, puzzle = board("Grizzly Bears")) {
            activateMana("Squandered Resources") shouldBe false
            human.manaPool.totalMana() shouldBe 0
        }
    })

package leyline.session.actions

import forge.card.MagicColor
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class ManaActivationFeeTest :
    SessionTest({
        val chariot = "Skyseer's Chariot|NamedCard:Boros Signet"

        fun board(
            landsAndPermanents: String,
            opponentPermanents: String = "",
        ): String =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=$landsAndPermanents
            aibattlefield=$opponentPermanents
            humanlibrary=Plains;Plains
            ailibrary=Mountain;Mountain
            """.trimIndent()

        fun List<Action>.manaOffer(instanceId: Int): Action =
            single { it.instanceId == instanceId && it.actionType == ActionType.ActivateMana }

        session(
            "Boros Signet quotes its seed mana and still pays it once",
            fullControl = true,
            puzzle = board("Boros Signet;Forest"),
        ) {
            val signet = human.battlefield.iid("Boros Signet")
            val offer =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq
                    .actionsList
                    .manaOffer(signet)
            val cost = offer.manaCostList.single()
            val forestActivated = activateMana("Forest")
            val signetActivated = activateMana("Boros Signet")
            assertSoftly {
                cost.colorList shouldBe listOf(ManaColor.Generic)
                cost.count shouldBe 1
                offer.isBatchable shouldBe false
                forestActivated shouldBe true
                signetActivated shouldBe true
                human.battlefield.card("Boros Signet").isTapped shouldBe true
                human.battlefield.card("Forest").isTapped shouldBe true
                human.manaPool.getAmountOfColor(MagicColor.RED) shouldBe 1
                human.manaPool.getAmountOfColor(MagicColor.WHITE) shouldBe 1
                human.manaPool.totalMana() shouldBe 2
            }
        }

        session(
            "unfunded mana abilities remain active and quote their adjusted or hybrid fee",
            fullControl = true,
            puzzle = board("Boros Signet;Forest;Cascade Bluffs", chariot),
        ) {
            val actions = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList
            val taxed = actions.manaOffer(human.battlefield.iid("Boros Signet")).manaCostList.single()
            val bluffsId = human.battlefield.iid("Cascade Bluffs")
            val bluffs = actions.filter { it.instanceId == bluffsId && it.actionType == ActionType.ActivateMana }
            assertSoftly {
                taxed.colorList shouldBe listOf(ManaColor.Generic)
                taxed.count shouldBe 3
                bluffs.size shouldBe 2
                bluffs.single { it.manaCostCount == 0 }.isBatchable shouldBe true
                val hybrid = bluffs.single { it.manaCostCount == 1 }.manaCostList.single()
                hybrid.colorList.shouldContainExactlyInAnyOrder(ManaColor.Blue_afc9, ManaColor.Red_afc9)
                hybrid.count shouldBe 1
                actions.manaOffer(human.battlefield.iid("Forest")).manaCostCount shouldBe 0
            }
        }

        for (taxed in listOf(false, true)) {
            session(
                if (taxed) "a mana tax prevents Sol Ring from batching" else "an untaxed Sol Ring can batch",
                fullControl = true,
                puzzle = board("Sol Ring", if (taxed) "Skyseer's Chariot|NamedCard:Sol Ring" else ""),
            ) {
                // protocol: Activate_Mana.batchable-mana-cost
                val actions = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList
                val offer = actions.manaOffer(human.battlefield.iid("Sol Ring"))
                assertSoftly {
                    offer.manaCostList.map { it.colorList to it.count } shouldBe
                        if (taxed) listOf(listOf(ManaColor.Generic) to 2) else emptyList()
                    offer.isBatchable shouldBe !taxed
                }
            }
        }

        session(
            "a mana ability can batch when a reduction removes its whole fee",
            fullControl = true,
            puzzle = board("Shimmering Grotto;Blossoming Tortoise"),
        ) {
            val land = human.battlefield.iid("Shimmering Grotto")
            val actions = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList
            val anyColor =
                actions.single {
                    it.instanceId == land && it.actionType == ActionType.ActivateMana && it.manaPaymentOptionsCount == 5
                }
            assertSoftly {
                anyColor.manaCostCount shouldBe 0
                anyColor.isBatchable shouldBe true
            }
        }

        session(
            "a tapped mana ability still quotes the adjusted fee on the inactive rail",
            fullControl = true,
            puzzle = board("Boros Signet|Tapped;Forest", chariot),
        ) {
            val signet = human.battlefield.iid("Boros Signet")
            val actions = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq
            val inactive = actions.inactiveActionsList.manaOffer(signet)
            assertSoftly {
                actions.actionsList.none { it.instanceId == signet } shouldBe true
                inactive.manaCostList.single().colorList shouldBe listOf(ManaColor.Generic)
                inactive.manaCostList.single().count shouldBe 3
                inactive.manaPaymentOptionsCount shouldBe 0
                inactive.manaSelectionsCount shouldBe 0
                inactive.isBatchable shouldBe false
            }
        }
    })

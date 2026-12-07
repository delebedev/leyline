package leyline.game.mapping

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/** A keyword cost, alternative cast or activation, is offered with its hybrid and Phyrexian symbols (protocol: Cast.two-color-hybrid). */
class AlternativeCastManaCostTest :
    SessionTest({
        session(
            "Graveyard Dig's alternative cost keeps its two-colour hybrid symbols",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Graveyard Dig
                humanbattlefield=Swamp;Forest;Forest;Forest
                humangraveyard=Grizzly Bears
                humanlibrary=Forest;Forest;Forest
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val iid = human.hand.iid("Graveyard Dig")
            val alternative =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq
                    .let { it.actionsList + it.inactiveActionsList }
                    .single { it.actionType == ActionType.Cast && it.instanceId == iid && it.alternativeGrpId != 0 }

            assertSoftly {
                alternative.alternativeGrpId shouldBeGreaterThan 0
                alternative.manaCostList.map { it.colorList to it.count } shouldContain
                    (listOf(ManaColor.Black_afc9, ManaColor.Green_afc9) to 2)
                alternative.manaCostList.map { it.abilityGrpId }.toSet() shouldBe setOf(alternative.alternativeGrpId)
            }
        }

        session(
            "Wistfulness's evoke cost of two hybrid symbols is offered with them",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Wistfulness
                humanbattlefield=Forest;Island
                humanlibrary=Forest;Forest;Forest
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val iid = human.hand.iid("Wistfulness")
            val evoke =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq
                    .actionsList
                    .single { it.actionType == ActionType.Cast && it.instanceId == iid && it.alternativeGrpId != 0 }

            evoke.manaCostList.map { it.colorList to it.count } shouldBe listOf(listOf(ManaColor.Green_afc9, ManaColor.Blue_afc9) to 2)
        }

        session(
            "Lashwrithe's equip cost of two Phyrexian symbols is offered with them",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Lashwrithe;Grizzly Bears;Swamp;Swamp
                humanlibrary=Forest;Forest;Forest
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val iid = human.battlefield.iid("Lashwrithe")
            val equip =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq
                    .actionsList
                    .single { it.actionType == ActionType.Activate_add3 && it.instanceId == iid }

            assertSoftly {
                equip.manaCostList.map { it.colorList to it.count } shouldBe
                    listOf(listOf(ManaColor.Black_afc9, ManaColor.Phyrexian_afc9) to 2)
                equip.autoTapSolution.autoTapActionsCount shouldBe 2
            }
        }
    })

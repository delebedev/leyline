package leyline.game.mapping

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/** An alternative-cost Cast publishes its two-colour hybrid symbols (protocol: Cast.two-color-hybrid). */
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
    })

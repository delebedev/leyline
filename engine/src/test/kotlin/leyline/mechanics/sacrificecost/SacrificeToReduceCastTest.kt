package leyline.mechanics.sacrificecost

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.NumericInputType

class SacrificeToReduceCastTest :
    SessionTest({
        session(
            "Dargo, the Shipwrecker resolves when sacrificing three artifacts leaves only {R} to pay",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Dargo, the Shipwrecker
                humanbattlefield=Mountain;Mind Stone;Mind Stone;Mind Stone
                humanlibrary=Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val stones =
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { it.name == "Mind Stone" }
                    .map(bridge::instanceId)
            holdNextNumericInput()
            castSpellByName("Dargo, the Shipwrecker").shouldBeTrue()
            val choose = allMessages.last { it.hasNumericInputReq() }.numericInputReq
            assertSoftly {
                choose.numericInputType shouldBe NumericInputType.ChooseX_ad80
                choose.maxValue shouldBe 3
            }

            val sacrifice = after { respondToNumericInput(3) }.expectOnePayCostsReq()
            sacrifice.effectCostReq.costSelection.idsList shouldContainExactlyInAnyOrder stones
            respondToEffectCost(stones)
            passUntilResolved(maxPasses = 8)

            assertSoftly {
                human.getZone(ZoneType.Battlefield).cards.count { it.name == "Dargo, the Shipwrecker" } shouldBe 1
                human.getZone(ZoneType.Graveyard).cards.count { it.name == "Mind Stone" } shouldBe 3
                human.battlefield
                    .card("Mountain")
                    .isTapped
                    .shouldBeTrue()
            }
        }

        session(
            "Dargo, the Shipwrecker resolves when the sacrificed Mind Stones also pay its mana",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Dargo, the Shipwrecker
                humanbattlefield=Mountain;Mind Stone;Mind Stone
                humanlibrary=Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val stones =
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { it.name == "Mind Stone" }
                    .map(bridge::instanceId)
            holdNextNumericInput()
            castSpellByName("Dargo, the Shipwrecker").shouldBeTrue()
            allMessages.last { it.hasNumericInputReq() }.numericInputReq.maxValue shouldBe 2

            after { respondToNumericInput(2) }.expectOnePayCostsReq()
            respondToEffectCost(stones)
            passUntilResolved(maxPasses = 8)

            assertSoftly {
                human.getZone(ZoneType.Battlefield).cards.count { it.name == "Dargo, the Shipwrecker" } shouldBe 1
                human.getZone(ZoneType.Graveyard).cards.count { it.name == "Mind Stone" } shouldBe 2
            }
        }
    })

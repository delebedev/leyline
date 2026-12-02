package leyline.behavior.cards

import forge.card.MagicColor
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.ints.shouldNotBeZero
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.beInExileOf
import leyline.testkit.beInGraveyardOf
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class GraveyardManaAbilityTest :
    SessionTest({
        session(
            "Jack-o'-Lantern offers its graveyard mana ability and the mana funds a spell",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humangraveyard=Jack-o'-Lantern
                humanbattlefield=Mountain
                humanhand=Fog
                humanlibrary=Forest;Forest;Forest
                aigraveyard=Jack-o'-Lantern
                ailibrary=Forest;Forest;Forest
            """,
        ) {
            val iid = human.graveyard.iid("Jack-o'-Lantern")
            val offer =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.actionType == ActionType.ActivateMana && cardByIid(it.instanceId)?.name == "Jack-o'-Lantern" }
            assertSoftly {
                offer.instanceId shouldBe iid
                offer.abilityGrpId.shouldNotBeZero()
                offer.manaPaymentOptionsList.any { option -> option.manaList.any { it.color == ManaColor.Green_afc9 } } shouldBe true
            }

            val activated = activateMana("Jack-o'-Lantern", selectedColor = ManaColor.Green_afc9)
            assertSoftly {
                activated shouldBe true
                "Jack-o'-Lantern" should beInExileOf(human)
                human.battlefield.card("Mountain").isTapped shouldBe true
                human.manaPool.getAmountOfColor(MagicColor.GREEN) shouldBe 1
                game().stack.isEmpty shouldBe true
            }

            val cast = castSpellByName("Fog")
            passUntilResolved()
            assertSoftly {
                cast shouldBe true
                "Fog" should beInGraveyardOf(human)
                human.manaPool.totalMana() shouldBe 0
                ai.graveyard.card("Jack-o'-Lantern").name shouldBe "Jack-o'-Lantern"
            }
        }
    })

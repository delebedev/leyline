package leyline.mechanics.fuse

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.game.mapping.ZoneIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.allGameObjects
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

/** Casting a split card with Fuse through the offer the player picks: both halves, or one (CR 702.102). */
class FuseCastTest :
    SessionTest({
        val board =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Alive // Well
            humanbattlefield=Forest;Forest;Forest;Forest;Plains
            humanlibrary=Forest;Forest
            ailibrary=Forest;Forest
            """.trimIndent()

        fun MatchFlowHarness.castOffer(faceName: String): Action {
            val iid = human.hand.iid("Alive // Well")
            return allMessages
                .last { it.hasActionsAvailableReq() }
                .actionsAvailableReq.actionsList
                .single {
                    it.actionType == ActionType.Cast && it.instanceId == iid && bridge.cardRepository.findNameByGrpId(it.grpId) == faceName
                }
        }

        fun MatchFlowHarness.centaurs() = human.getCardsIn(ZoneType.Battlefield).count { it.isToken && it.isCreature }

        session("the fused cast resolves both halves in order", puzzle = board) {
            val cast = messageSnapshot()
            submitAction(castOffer("Alive // Well"))
            val stackSpell =
                messagesSince(cast).allGameObjects().first {
                    it.type == GameObjectType.Card && it.zoneId == ZoneIds.STACK
                }
            passUntilResolved()
            // Alive makes the Centaur first, so Well counts it.
            assertSoftly {
                bridge.cardRepository.findNameByGrpId(stackSpell.grpId) shouldBe "Alive // Well"
                centaurs() shouldBe 1
                human.life shouldBe 22
                human.getCardsIn(ZoneType.Graveyard).map { it.name } shouldBe listOf("Alive // Well")
                human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped } shouldBe 5
            }
        }

        session("casting one half resolves only that half", puzzle = board) {
            submitAction(castOffer("Alive"))
            passUntilResolved()
            assertSoftly {
                centaurs() shouldBe 1
                human.life shouldBe 20
                human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped } shouldBe 4
            }
        }
    })

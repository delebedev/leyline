package leyline.session.costs

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.allGameObjects
import leyline.testkit.battlefield
import leyline.testkit.detailInt
import leyline.testkit.hand
import leyline.testkit.hasDetail
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionReq
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import forge.game.zone.ZoneType as ForgeZoneType

/** A choice made for a cast the player cancels belongs to that cast: the same card cast again carries only its own. */
class CancelledCastChoiceTest :
    SessionTest({
        fun board(
            card: String,
            extra: String,
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$card
            humanbattlefield=Mountain;Mountain;Mountain;Mountain;Mountain;$extra
            humanlibrary=Mountain
            aibattlefield=Centaur Courser
            ailibrary=Mountain
            """.trimIndent()

        /** Casts [card] with its optional cost, cancels at the target request, then casts it without the cost. */
        fun MatchFlowHarness.recastWithoutTheCost(
            card: String,
            target: Int,
        ): Int {
            val options = castSpellUntilCastingTimeOptionsReq(card)
            after { respondToOptionalCost(options.castingTimeOptionReqList.first { it.ctoId != 0 }.ctoId) }.expectOneSelectTargetsReq()
            cancelAction()
            val recast = messageSnapshot()
            castSpellUntilCastingTimeOptionsReq(card)
            after { respondToOptionalCost(0) }.expectOneSelectTargetsReq()
            selectTargets(listOf(target))
            passUntil(maxPasses = 6) { game().stack.isEmpty } shouldBe true
            return recast
        }

        fun MatchFlowHarness.latestActions() = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList

        /** Takes the opponent's creature with Kari Zev's Expertise, then accepts the free cast it offers. */
        fun MatchFlowHarness.castFreeWithExpertise() {
            holdNextOptionalAction()
            castSpellByName("Kari Zev's Expertise") shouldBe true
            selectTargets(listOf(ai.battlefield.iid("Centaur Courser")))
            passUntil(maxPasses = 8) {
                allMessages.any { it.hasActionsAvailableReq() && it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL }
            } shouldBe true
            submitAction(latestActions().first { it.actionType == ActionType.Cast })
        }

        /** Accepts [bargain], targets [target] and sacrifices Ornithopter. Returns the additional-cost rows the cast names. */
        fun MatchFlowHarness.costRowsAfterBargain(
            bargain: CastingTimeOptionReq,
            target: Int,
        ): List<Int> {
            respondToOptionalCost(bargain.ctoId)
            selectTargets(listOf(target))
            respondToEffectCost(listOf(human.battlefield.iid("Ornithopter")))
            passUntil(maxPasses = 6) { allMessages.any { it.hasGroupReq() } } shouldBe true
            return allMessages
                .persistentAnnotationsOfType(AnnotationType.CastingTimeOption)
                .filter { it.hasDetail(DetailKeys.ADDITIONAL_COST_GRP_ID) }
                .map { it.detailInt(DetailKeys.ADDITIONAL_COST_GRP_ID) }
                .distinct()
        }

        session("an unkicked cast after a cancelled kicked one shows no kicker", puzzle = board("Burst Lightning", "Mountain")) {
            val recast = recastWithoutTheCost("Burst Lightning", OPPONENT_SEAT)
            assertSoftly {
                messagesSince(recast).persistentAnnotationsOfType(AnnotationType.CastingTimeOption).shouldBeEmpty()
                human.getZone(ForgeZoneType.Battlefield).cards.count { it.isTapped } shouldBe 1
                ai.life shouldBe 18
            }
        }

        session("a cast without bargain after a cancelled bargained one shows no cost", puzzle = board("Torch the Tower", "Ornithopter")) {
            val recast = recastWithoutTheCost("Torch the Tower", ai.battlefield.iid("Centaur Courser"))
            assertSoftly {
                messagesSince(recast).persistentAnnotationsOfType(AnnotationType.CastingTimeOption).shouldBeEmpty()
                human.battlefield.card("Ornithopter").name shouldBe "Ornithopter"
            }
        }

        session(
            "a creature cast for free after its cancelled Adventure half is the creature",
            forgeCatalog = true,
            puzzle = board("Kari Zev's Expertise;Embereth Shieldbreaker", "Mountain;Ornithopter"),
        ) {
            val creature = human.hand.card("Embereth Shieldbreaker")
            after { submitAction(latestActions().first { it.actionType == ActionType.CastAdventure }) }.expectOneSelectTargetsReq()
            cancelAction()

            castFreeWithExpertise()
            passUntil(maxPasses = 6) { game().stack.isEmpty } shouldBe true

            assertSoftly {
                human.battlefield.card("Embereth Shieldbreaker").id shouldBe creature.id
                allMessages
                    .allGameObjects()
                    .last { it.zoneId == ZoneIds.STACK && it.type == GameObjectType.Card }
                    .grpId shouldBe bridge.cardRepository.findGrpIdByName("Embereth Shieldbreaker")
            }
        }

        session("a bargained cast from priority shows its cost", puzzle = board("Torch the Tower", "Ornithopter")) {
            val options = castSpellUntilCastingTimeOptionsReq("Torch the Tower")
            val bargain = options.castingTimeOptionReqList.first { it.ctoId != 0 }
            costRowsAfterBargain(bargain, ai.battlefield.iid("Centaur Courser")) shouldBe listOf(bargain.grpId)
        }

        session(
            "a bargained cast during a resolution shows its cost",
            forgeCatalog = true,
            puzzle = board("Kari Zev's Expertise;Torch the Tower", "Ornithopter"),
        ) {
            castFreeWithExpertise()
            val bargain =
                allMessages
                    .last { it.hasCastingTimeOptionsReq() }
                    .castingTimeOptionsReq.castingTimeOptionReqList
                    .first { it.ctoId != 0 }
            costRowsAfterBargain(bargain, human.battlefield.iid("Centaur Courser")) shouldBe listOf(bargain.grpId)
        }
    })

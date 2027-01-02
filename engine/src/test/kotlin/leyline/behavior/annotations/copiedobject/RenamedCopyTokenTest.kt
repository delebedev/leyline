package leyline.behavior.annotations.copiedobject

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.allAnnotations
import leyline.testkit.allGameObjects
import leyline.testkit.allPersistentAnnotations
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.SubType

class RenamedCopyTokenTest :
    SessionTest({
        fun board(artifacts: String) =
            """
            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Mishra, Eminent One;$artifacts
            humanlibrary=Island;Island;Island
            aibattlefield=Forest
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        fun MatchFlowHarness.chooseCopyTarget(iid: Int): Int {
            check(passUntil { allMessages.lastOrNull()?.hasSelectTargetsReq() == true })
            val targeting = allMessages.last { it.hasSelectTargetsReq() }.selectTargetsReq
            targeting.targetsList
                .single()
                .targetsList
                .map { it.targetInstanceId } shouldContain iid
            selectTargets(listOf(iid))
            return targeting.sourceId
        }

        fun MatchFlowHarness.firstCatalogAbility(
            grpId: Int,
            effect: String,
        ): Int {
            val catalog = bridge.cardRepository
            return checkNotNull(catalog.findByGrpId(grpId))
                .abilityIds
                .first { (row, _) -> catalog.findAbilityLocalization(row)?.text?.contains(effect, ignoreCase = true) == true }
                .first
        }

        session(
            "a renamed copy token publishes Wellspring's definition and resolves its draw trigger",
            puzzle = board("Ichor Wellspring"),
            fullControl = true,
        ) {
            val wellspring = human.battlefield.iid("Ichor Wellspring")
            val copiedGrpId = accumulator.objects.getValue(wellspring).grpId
            // Wellspring declares its entry trigger before its identically worded death trigger.
            val drawGrpId = firstCatalogAbility(copiedGrpId, "draw a card")
            val hand = human.getZone(ZoneType.Hand)
            val handBefore = hand.size()
            chooseCopyTarget(wellspring)
            check(passUntil { allMessages.allAnnotations().any { AnnotationType.TokenCreated in it.typeList } })
            val token = human.battlefield.card("Mishra's Warform")
            val tokenIid = human.battlefield.iid(token)
            val shown = accumulator.objects.getValue(tokenIid)
            check(passUntil { hand.size() > handBefore })
            val trigger = allMessages.allGameObjects().first { it.type == GameObjectType.Ability && it.parentId == tokenIid }
            // protocol: Ability.definition
            assertSoftly {
                hand.size() shouldBe handBefore + 1
                trigger.grpId shouldBe drawGrpId
                trigger.objectSourceGrpId shouldBe copiedGrpId
                shown.grpId shouldBe copiedGrpId
                shown.type shouldBe GameObjectType.Token
                shown.isCopy shouldBe true
                shown.power.value shouldBe 4
                shown.toughness.value shouldBe 4
                shown.cardTypesList shouldContain CardType.Artifact_a80b
                shown.cardTypesList shouldContain CardType.Creature
                shown.subtypesList shouldContain SubType.Construct
                token.hasKeyword("Haste") shouldBe true
                allMessages
                    .allPersistentAnnotations()
                    .filter { AnnotationType.CopiedObject in it.typeList }
                    .flatMap { it.affectedIdsList } shouldNotContain tokenIid
            }

            val disconnectedAt = allMessages.size
            reconnectLocalSeat()
            val full = allMessages.drop(disconnectedAt).gameStateMessages().first { it.type == GameStateType.Full }
            full.gameObjectsList.single { it.instanceId == tokenIid }.grpId shouldBe copiedGrpId
        }

        session(
            "a renamed copy of a copied artifact targets with the copied definition's trigger",
            puzzle = board("Mirage Mirror;Spine of Ish Sah;Island;Island"),
            fullControl = true,
        ) {
            val mirror = human.battlefield.card("Mirage Mirror")
            val mirrorIid = human.battlefield.iid(mirror)
            val spine = human.battlefield.iid("Spine of Ish Sah")
            val copiedGrpId = accumulator.objects.getValue(spine).grpId
            val destroyGrpId = firstCatalogAbility(copiedGrpId, "destroy target permanent")
            activateAbility("Mirage Mirror").shouldBeTrue()
            selectTargets(listOf(spine))
            check(passUntil { mirror.isCloned })
            accumulator.objects.getValue(mirrorIid).overlayGrpId shouldBe copiedGrpId

            val mishraTrigger = chooseCopyTarget(mirrorIid)
            check(
                passUntil {
                    allMessages.lastOrNull()?.let { it.hasSelectTargetsReq() && it.selectTargetsReq.sourceId != mishraTrigger } == true
                },
            )
            val tokenIid = human.battlefield.iid("Mishra's Warform")
            val request = allMessages.last { it.hasSelectTargetsReq() }.selectTargetsReq
            val trigger = accumulator.objects.getValue(request.sourceId)
            val forest = ai.battlefield.iid("Forest")
            selectTargets(listOf(forest))
            check(passUntil { ai.getZone(ZoneType.Graveyard).cards.any { it.name == "Forest" } })
            // protocol: Ability.definition
            assertSoftly {
                request.abilityGrpId shouldBe destroyGrpId
                trigger.grpId shouldBe destroyGrpId
                trigger.parentId shouldBe tokenIid
                trigger.objectSourceGrpId shouldBe copiedGrpId
                accumulator.objects.getValue(tokenIid).grpId shouldBe copiedGrpId
                ai.graveyard.card("Forest").name shouldBe "Forest"
            }
        }

        session(
            "a renamed copy of an artifact's back face offers that face's activated ability",
            puzzle = board("Braided Net|Transformed;Island;Island;Island;Island"),
            fullControl = true,
        ) {
            fun offeredActivation(iid: Int) =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.instanceId == iid && it.actionType == ActionType.Activate_add3 }

            val quipu = human.battlefield.iid("Braided Quipu")
            val original = offeredActivation(quipu)
            val row = firstCatalogAbility(accumulator.objects.getValue(quipu).grpId, "Draw a card for each artifact")
            original.abilityGrpId shouldBe row
            chooseCopyTarget(quipu)
            check(passUntil { allMessages.allAnnotations().any { AnnotationType.TokenCreated in it.typeList } })

            val copy = offeredActivation(human.battlefield.iid("Mishra's Warform"))
            copy.abilityGrpId shouldBe row
            val hand = human.getZone(ZoneType.Hand)
            val before = hand.size()
            submitAction(copy)
            check(passUntil { hand.size() > before })
            hand.size() shouldBe before + 2
        }
    })

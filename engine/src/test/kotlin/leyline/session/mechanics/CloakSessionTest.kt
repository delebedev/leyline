package leyline.session.mechanics

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.game.data.KeywordAbilityIds
import leyline.testkit.SessionTest
import leyline.testkit.allActions
import leyline.testkit.haveManaCost
import leyline.testkit.performAction
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CardColor
import wotc.mtgo.gre.external.messaging.Messages.CardType

private fun cloakPuzzle(
    topCard: String,
    extra: String = "",
) = """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Cryptic Coat
    humanbattlefield=Island;Island;Island;Island;Island;Forest$extra
    humanlibrary=$topCard;Plains;Plains
    ailibrary=Forest;Forest;Forest;Forest
    """.trimIndent()

/** The cloak ability, as FaceDown.cloak-reason and Special_TurnFaceUp.mana-cost-ability name it. */
private const val CLOAK_ABILITY = 314

// protocol: FaceDown.cloak-reason, Special_TurnFaceUp.mana-cost-ability
class CloakSessionTest :
    SessionTest({
        session(
            "a cloaked card shows a granted color while its printed face stays hidden",
            puzzle = cloakPuzzle("Centaur Courser", ";Darkest Hour"),
        ) {
            castSpellByName("Cryptic Coat") shouldBe true
            passUntil { human.getZone(ZoneType.Battlefield).cards.any { it.isCloaked } } shouldBe true
            val cloaked = human.getZone(ZoneType.Battlefield).cards.single { it.isCloaked }
            val id = human.battlefield.iid(cloaked)
            cloaked.color.hasBlack() shouldBe true
            val shown = accumulator.objects.getValue(id)
            assertSoftly {
                shown.isFacedown shouldBe true
                shown.overlayGrpId shouldBe 3
                shown.colorList shouldBe listOf(CardColor.Black_a3b0)
            }
        }

        session(
            "Cryptic Coat cloaks, attaches, and turns a creature face up for its mana cost",
            puzzle = cloakPuzzle("Centaur Courser"),
            turns = 4,
        ) {
            castSpellByName("Cryptic Coat") shouldBe true
            passUntil(maxPasses = 10) {
                human.getZone(ZoneType.Battlefield).cards.any { it.isCloaked }
            } shouldBe true

            val cloaked = human.getZone(ZoneType.Battlefield).cards.single { it.isCloaked }
            val coat = human.getZone(ZoneType.Battlefield).cards.single { it.name == "Cryptic Coat" }
            val cloakedIid = bridge.instanceId(cloaked)
            val coatIid = bridge.instanceId(coat)
            val offer =
                allMessages
                    .allActions()
                    .lastOrNull {
                        it.actionType == ActionType.SpecialTurnFaceUp_add3 && it.instanceId == cloakedIid
                    }
            val cloakedObject = accumulator.objects[cloakedIid] ?: error("No accumulated object $cloakedIid")
            val coatObject = accumulator.objects[coatIid] ?: error("No accumulated object $coatIid")
            val turnUp = requireNotNull(offer) { "No turn-face-up offer for cloaked creature" }
            val faceDownAnnotation =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.persistentAnnotationsList }
                    .last { AnnotationType.FaceDown in it.typeList && cloakedIid in it.affectedIdsList }

            assertSoftly {
                cloaked.isFaceDown shouldBe true
                cloaked.hasKeyword("Ward:2") shouldBe true
                coat.isAttachedToEntity(cloaked) shouldBe true
                cloakedObject.isFacedown shouldBe true
                cloakedObject.overlayGrpId shouldBe 3
                cloakedObject.cardTypesList shouldContainExactly listOf(CardType.Creature)
                cloakedObject.power.value shouldBe 3
                cloakedObject.toughness.value shouldBe 2
                cloakedObject.uniqueAbilitiesList.single().grpId shouldBe KeywordAbilityIds.WARD_TWO
                coatObject.parentId shouldBe cloakedIid
                faceDownAnnotation.detailsList.associate { it.key to it.valueInt32List.single() } shouldBe
                    mapOf("REASON" to 7, "abilityGrpId" to CLOAK_ABILITY)
                turnUp.alternativeGrpId shouldBe CLOAK_ABILITY
                allMessages
                    .allActions()
                    .filter { it.actionType == ActionType.SpecialTurnFaceUp_add3 && it.instanceId == cloakedIid }
                    .none { it.alternativeGrpId == KeywordAbilityIds.WARD_TWO } shouldBe true
                turnUp.manaCostList.map { it.abilityGrpId }.toSet() shouldBe setOf(CLOAK_ABILITY)
                turnUp.abilityGrpId shouldBe 0
                turnUp should haveManaCost(generic = 2, green = 1)
            }

            send(submitWithGsId(performAction(turnUp)))
            drainSink()

            assertSoftly {
                cloaked.isFaceDown shouldBe false
                cloaked.name shouldBe "Centaur Courser"
                coat.isAttachedToEntity(cloaked) shouldBe true
            }
        }

        session(
            "cloaked noncreature has no turn-face-up action",
            puzzle = cloakPuzzle("Island"),
            turns = 4,
        ) {
            castSpellByName("Cryptic Coat") shouldBe true
            passUntil(maxPasses = 10) {
                human.getZone(ZoneType.Battlefield).cards.any { it.isCloaked }
            } shouldBe true

            val cloaked = human.getZone(ZoneType.Battlefield).cards.single { it.isCloaked }
            val cloakedIid = bridge.instanceId(cloaked)
            val hasTurnUp =
                allMessages
                    .allActions()
                    .any { it.actionType == ActionType.SpecialTurnFaceUp_add3 && it.instanceId == cloakedIid }

            assertSoftly {
                cloaked.isFaceDown shouldBe true
                cloaked.hasKeyword("Ward:2") shouldBe true
                hasTurnUp shouldBe false
            }
        }
    })

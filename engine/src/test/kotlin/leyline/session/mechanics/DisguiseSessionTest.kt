package leyline.session.mechanics

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.getNonManaActivatedAbilities
import leyline.game.codes.DetailKeys
import leyline.game.data.KeywordAbilityIds
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import leyline.testkit.haveManaCost
import leyline.testkit.performAction
import leyline.testkit.shouldHaveNoLostPlays
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

private val DISGUISE_FORUM_FAMILIAR_PUZZLE =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=4

    humanhand=Forum Familiar
    humanbattlefield=Plains;Plains;Plains;Plains;Plains;Forest
    humanlibrary=Plains;Plains;Plains;Plains
    ailibrary=Forest;Forest;Forest;Forest
    """.trimIndent()

class DisguiseSessionTest :
    SessionTest({
        session(
            "an opponent's face-down spell resolves under the face-down identity",
            puzzle =
                """
                ActivePlayer=AI
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                aihand=Forum Familiar
                aibattlefield=Forest;Forest;Forest
                ailibrary=Forest;Forest;Forest;Forest
                humanlibrary=Plains;Plains;Plains;Plains
                """.trimIndent(),
            turns = 6,
            aiScript = listOf(ScriptedAction.CastSpell("Forum Familiar", faceDown = true)),
        ) {
            passUntil(maxPasses = 6) { ai.getCreaturesInPlay().isNotEmpty() } shouldBe true
            val resolution =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.annotationsList }
                    .filter { AnnotationType.ResolutionStart in it.typeList || AnnotationType.ResolutionComplete in it.typeList }
            val permanent =
                allMessages
                    .last { msg -> msg.gameStateMessage.gameObjectsList.any { it.instanceId == resolution.first().affectorId } }
                    .gameStateMessage.gameObjectsList
                    .single { it.instanceId == resolution.first().affectorId }

            // protocol: ResolutionStart.grpid
            assertSoftly {
                resolution shouldHaveSize 2
                permanent.isFacedown shouldBe true
                resolution.forEach { annotation ->
                    annotation.detailsList.single { it.key == DetailKeys.GRPID }.valueInt32List shouldBe listOf(permanent.grpId)
                }
            }
        }

        session(
            "disguise cast emits FaceDown on the battlefield iid immediately",
            puzzle = DISGUISE_FORUM_FAMILIAR_PUZZLE,
            turns = 6,
        ) {
            val before = messageSnapshot()
            castSpellByName("Forum Familiar", alternativeGrpId = KeywordAbilityIds.DISGUISE) shouldBe true
            passPriority()

            val firstFaceDownGsm =
                gameStateMessagesSince(before).firstOrNull { gsm ->
                    gsm.persistentAnnotationsList.any { AnnotationType.FaceDown in it.typeList }
                }
            firstFaceDownGsm shouldNotBe null

            val faceDownPermanent =
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.isFaceDown }
            val battlefieldIid = bridge.instanceId(faceDownPermanent)
            val faceDown =
                firstFaceDownGsm!!.persistentAnnotationsList.first { AnnotationType.FaceDown in it.typeList }
            val faceDownIid = faceDown.affectedIdsList.single()

            assertSoftly {
                faceDownIid shouldBe battlefieldIid
                faceDown.affectorId shouldBe faceDownIid
            }
        }

        session(
            "face-down disguise permanent exposes turn-face-up in activation index space",
            puzzle = DISGUISE_FORUM_FAMILIAR_PUZZLE,
            turns = 6,
        ) {
            castSpellByName("Forum Familiar", alternativeGrpId = KeywordAbilityIds.DISGUISE) shouldBe true
            passPriority()

            val faceDown =
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .firstOrNull { it.isFaceDown }
            faceDown shouldNotBe null

            val turnFaceUpAbilities =
                getNonManaActivatedAbilities(faceDown!!, human)
                    .filter { it.isDisguiseUp }
            turnFaceUpAbilities shouldHaveSize 1
        }

        session(
            "printed cast of a disguise card does not use the face-down cast SA",
            puzzle = DISGUISE_FORUM_FAMILIAR_PUZZLE,
            turns = 6,
        ) {
            castSpellByName("Forum Familiar") shouldBe true
            passPriority()

            val familiar =
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.name == "Forum Familiar" }

            assertSoftly {
                familiar.isFaceDown shouldBe false
                familiar.netPower shouldBe 1
                familiar.netToughness shouldBe 1
            }
        }

        session(
            "Special_TurnFaceUp action flips a face-down disguise permanent",
            puzzle = DISGUISE_FORUM_FAMILIAR_PUZZLE,
            turns = 6,
        ) {
            castSpellByName("Forum Familiar", alternativeGrpId = KeywordAbilityIds.DISGUISE) shouldBe true
            passPriority()
            val faceDown =
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.isFaceDown }
            val faceDownIid = bridge.instanceId(faceDown)

            send(
                submitWithGsId(
                    performAction {
                        actionType = ActionType.SpecialTurnFaceUp_add3
                        instanceId = faceDownIid
                    },
                ),
            )
            drainSink()

            val familiar =
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.id == faceDown.id }

            assertSoftly {
                familiar.isFaceDown shouldBe false
                familiar.netPower shouldBe 1
                familiar.netToughness shouldBe 1
                allMessages.any { it.hasSelectTargetsReq() } shouldBe true
            }
        }

        for ((name, disguise) in listOf("Zoetic Cavern" to false, "Branch of Vitu-Ghazi" to true)) {
            session(
                "$name, a land, is cast face down from hand",
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=$name
                    humanbattlefield=Forest;Forest;Forest;Forest;Forest;Forest
                    humanlibrary=Plains;Plains;Plains;Plains
                    ailibrary=Forest;Forest;Forest;Forest
                    """.trimIndent(),
                turns = 6,
                offerDiff = true,
            ) {
                val iid = human.hand.iid(name)
                val offers =
                    allMessages
                        .last { it.hasActionsAvailableReq() }
                        .actionsAvailableReq.actionsList
                        .filter { it.instanceId == iid }
                // One land play and one face-down cast; never a cast of the land itself.
                offers.map { it.actionType } shouldBe listOf(ActionType.Play_add3, ActionType.Cast)
                val faceDownCast = offers.last()
                faceDownCast.alternativeGrpId shouldNotBe 0
                if (disguise) faceDownCast.alternativeGrpId shouldBe KeywordAbilityIds.DISGUISE
                faceDownCast should haveManaCost(generic = 3)
                bridge.offerDiffDiagnostics.snapshot().shouldHaveNoLostPlays()

                submitAction(faceDownCast)
                passUntilResolved()
                val permanent = human.getZone(ZoneType.Battlefield).cards.single { it.isFaceDown }
                assertSoftly {
                    permanent.isCreature shouldBe true
                    permanent.netPower shouldBe 2
                    getNonManaActivatedAbilities(permanent, human).count {
                        if (disguise) it.isDisguiseUp else it.isMorphUp
                    } shouldBe 1
                }
                bridge.offerDiffDiagnostics.snapshot().shouldHaveNoLostPlays()
            }
        }
    })

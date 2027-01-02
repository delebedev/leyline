package leyline.game.mapping

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.codes.DetailKeys
import leyline.testkit.*
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.KeyValuePairValueType
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

class LandPlayPermissionSessionTest :
    SessionTest({
        session(
            "Explore keeps its original spell source after the extra play is used and on reconnect",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Explore;Mountain;Island;Plains
                humanbattlefield=Forest;Forest
                humanlibrary=Swamp;Forest;Forest
                ailibrary=Forest;Forest;Forest
            """,
            turns = 3,
            fullControl = true,
        ) {
            assertSoftly {
                playLand("Mountain") shouldBe true
                playLand("Island") shouldBe false
            }
            castSpellByName("Explore") shouldBe true
            val source =
                accumulator.zones.values
                    .single { it.type == ZoneType.Stack }
                    .objectInstanceIdsList
                    .single()
            val sourceAbility =
                accumulator.objects
                    .getValue(source)
                    .uniqueAbilitiesList
                    .single()
                    .grpId
            val resolved = after { passUntilResolved() }.messages
            val retiredSpell = human.graveyard.iid("Explore")
            retiredSpell shouldNotBe source
            human.maxLandPlays shouldBe 2
            val row = resolved.persistentAnnotationsOfType(AnnotationType.MiscContinuousEffect).single()
            assertLandGrant(row, source)
            row.detailInt(DetailKeys.GRPID) shouldBe sourceAbility

            val spent = after { playLand("Island") shouldBe true }.messages
            assertSoftly {
                playLand("Plains") shouldBe false
                val landOffers = accumulator.actions!!.actionsList.filter { it.actionType == ActionType.Play_add3 }
                landOffers.map { it.instanceId } shouldNotContain human.hand.iid("Plains")
                spent.persistentAnnotationsOfType(AnnotationType.MiscContinuousEffect) shouldBe emptyList()
                spent.deletedPersistentAnnotationIds() shouldNotContain row.id
            }
            val reconnected = after { reconnectLocalSeat() }.messages.gameStateMessages().first { it.type == GameStateType.Full }
            reconnected.persistentAnnotationsList.filter { AnnotationType.MiscContinuousEffect in it.typeList } shouldBe listOf(row)

            val nextTurn = after { passUntilTurn(2) }.messages
            turn() shouldBe 2
            nextTurn.deletedPersistentAnnotationIds() shouldContain row.id
        }

        session(
            "Azusa's chapter names its original parent even if it leaves before resolution",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Azusa's Many Journeys;Disenchant;Mountain;Island;Plains
                humanbattlefield=Forest;Forest;Plains;Plains
                humanlibrary=Forest;Forest;Forest
                ailibrary=Forest;Forest;Forest
            """,
            turns = 4,
            fullControl = true,
        ) {
            playLand("Mountain") shouldBe true
            castSpellByName("Azusa's Many Journeys") shouldBe true
            passUntil {
                game()
                    .stack
                    .peek()
                    ?.spellAbility
                    ?.isTrigger == true
            }
            val saga = human.battlefield.card("Azusa's Many Journeys")
            val source = human.battlefield.iid("Azusa's Many Journeys")
            val destroyed =
                after {
                    castSpellByName("Disenchant") shouldBe true
                    selectTargetsIterative(listOf(source))
                    submitTargets()
                    passUntil { human.getZone(human.graveyard.zone).cards.any { it.id == saga.id } }
                }.messages
            assertSoftly {
                human.graveyard.iid("Azusa's Many Journeys") shouldNotBe source
                human.maxLandPlays shouldBe 1
                destroyed.persistentAnnotationsOfType(AnnotationType.MiscContinuousEffect) shouldBe emptyList()
            }
            val resolved = after { passUntil { human.maxLandPlays == 2 } }.messages
            human.maxLandPlays shouldBe 2
            val row = resolved.persistentAnnotationsOfType(AnnotationType.MiscContinuousEffect).single()
            assertLandGrant(row, source)
            val chapter = resolved.annotationsOfType(AnnotationType.ResolutionComplete).last()
            row.detailInt(DetailKeys.GRPID) shouldBe chapter.detailInt(DetailKeys.GRPID)
            assertSoftly {
                playLand("Island") shouldBe true
                playLand("Plains") shouldBe false
            }
            val nextTurn = after { passUntilTurn(2) }.messages
            turn() shouldBe 2
            nextTurn.deletedPersistentAnnotationIds() shouldContain row.id
            passUntil(maxPasses = 35) { turn() == 3 && phase() == "MAIN1" }
            assertSoftly {
                (turn() to phase()) shouldBe (3 to "MAIN1")
                playLand("Plains") shouldBe true
                playLand("Forest") shouldBe false
            }
        }
    })

// protocol: MiscContinuousEffect.land-qualification
private fun assertLandGrant(
    row: AnnotationInfo,
    source: Int,
) {
    assertSoftly {
        row.typeList shouldBe listOf(AnnotationType.MiscContinuousEffect, AnnotationType.Qualification)
        row.affectedIdsList shouldBe listOf(SessionTest.HUMAN_SEAT)
        row.affectorId shouldBe source
        row.detailsList.map { it.key }.toSet() shouldBe
            setOf(
                ADDITIONAL_LANDS,
                DetailKeys.SOURCE_PARENT,
                DetailKeys.GRPID,
                DetailKeys.QUALIFICATION_TYPE,
                DetailKeys.QUALIFICATION_SUBTYPE,
            )
        row.detailsList.map { it.type }.toSet() shouldBe setOf(KeyValuePairValueType.Int32)
        row.detailInt(ADDITIONAL_LANDS) shouldBe 1
        row.detailInt(DetailKeys.SOURCE_PARENT) shouldBe source
        row.detailInt(DetailKeys.QUALIFICATION_TYPE) shouldBe ADDITIONAL_LAND_PLAY
        row.detailInt(DetailKeys.QUALIFICATION_SUBTYPE) shouldBe 0
    }
}

private const val ADDITIONAL_LANDS = "additional_lands"
private const val ADDITIONAL_LAND_PLAY = 66

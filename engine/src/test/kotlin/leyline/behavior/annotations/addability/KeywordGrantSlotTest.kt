package leyline.behavior.annotations.addability

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.game.codes.KeywordGrpIds
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

private val FLYING = checkNotNull(KeywordGrpIds.forKeyword("Flying"))

/**
 * A keyword counter's grant names, in its row's `UniqueAbilityId`, the creature's `uniqueAbilities` slot for
 * the keyword, through count changes and on the attacker echo.
 */
// protocol: Counter.keyword-grant
class KeywordGrantSlotTest :
    SessionTest({

        fun AnnotationInfo.ints(key: String) = detailsList.firstOrNull { it.key == key }?.valueInt32List.orEmpty()

        session(
            "a flying counter's grant names the creature's flying slot as the count changes and when it attacks",
            puzzleFile = "data/puzzles/keyword-counter.pzl",
        ) {
            val bearsIid = human.battlefield.iid("Grizzly Bears")

            fun flyingCounterRow(): AnnotationInfo =
                bridge
                    .projectionStateSnapshot()
                    .persistentAnnotations.activeAnnotations.values
                    .filter { AnnotationType.Counter_803b in it.typeList && bearsIid in it.affectedIdsList }
                    .shouldHaveSize(1)
                    .single()

            fun flyingSlots() =
                accumulator.objects
                    .getValue(bearsIid)
                    .uniqueAbilitiesList
                    .filter { it.grpId == FLYING }

            val slots =
                (1..2).map { count ->
                    castSpellByName("Wingspan Mentor") shouldBe true
                    passUntilResolved()
                    selectTargets(listOf(bearsIid))
                    passUntilResolved()
                    val row = flyingCounterRow()
                    withClue("after counter $count") {
                        assertSoftly {
                            row.ints(DetailKeys.COUNT) shouldBe listOf(count)
                            row.typeList shouldContain AnnotationType.AddAbility_af5a
                            flyingSlots().shouldHaveSize(1)
                            row.ints(DetailKeys.UNIQUE_ABILITY_ID) shouldBe listOf(flyingSlots().single().id)
                        }
                    }
                    row.ints(DetailKeys.UNIQUE_ABILITY_ID)
                }
            slots[1] shouldBe slots[0]

            advanceToCombat()
            val echoedBears =
                toggleAttackers(listOf(bearsIid))
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.gameObjectsList }
                    .last { it.instanceId == bearsIid }
            echoedBears.uniqueAbilitiesList.filter { it.grpId == FLYING }.map { it.id } shouldBe slots[1]
        }
    })

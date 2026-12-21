package leyline.behavior.annotations.addability

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.game.codes.KeywordGrpIds
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

private val FLYING = checkNotNull(KeywordGrpIds.forKeyword("Flying"))
private val HASTE = checkNotNull(KeywordGrpIds.forKeyword("Haste"))

/**
 * A keyword grant names, in its row's `UniqueAbilityId`, the recipient's `uniqueAbilities` slot for the
 * granted ability, whether a keyword counter or a static ability grants it.
 */
// protocol: AddAbility.unique-ability-slot
// protocol: Counter.keyword-grant
class KeywordGrantSlotTest :
    SessionTest({

        fun AnnotationInfo.ints(key: String) = detailsList.firstOrNull { it.key == key }?.valueInt32List.orEmpty()

        session(
            "a flying counter's grant names the creature's flying slot as the count changes",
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
        }

        session(
            "an anthem's keyword grant names each creature's own slot for the keyword",
            puzzleFile = "data/puzzles/keyword-grant-source-removal.pzl",
        ) {
            val fervorIid = human.battlefield.iid("Fervor")
            val creatures = listOf("Cloudshredder Sliver", "Sentinel Sliver", "Healer's Hawk").map { human.battlefield.iid(it) }
            val effectIds =
                bridge
                    .projectionStateSnapshot()
                    .persistentAnnotations.activeAnnotations.values
                    .flatMap { it.ints(DetailKeys.EFFECT_ID) }
                    .toSet()
            val hasteGrants =
                bridge
                    .projectionStateSnapshot()
                    .persistentAnnotations.activeAnnotations.values
                    .filter {
                        AnnotationType.AddAbility_af5a in it.typeList &&
                            it.affectorId == fervorIid &&
                            it.ints(DetailKeys.GRPID) == listOf(HASTE)
                    }
            assertSoftly {
                hasteGrants.flatMap { it.affectedIdsList }.toSet() shouldBe creatures.toSet()
                for (creatureIid in creatures) {
                    val row = hasteGrants.single { creatureIid in it.affectedIdsList }
                    val hasteSlots =
                        accumulator.objects
                            .getValue(creatureIid)
                            .uniqueAbilitiesList
                            .filter { it.grpId == HASTE }
                            .map { it.id }
                    withClue("creature $creatureIid") {
                        hasteSlots shouldContain row.ints(DetailKeys.UNIQUE_ABILITY_ID).single()
                        effectIds shouldNotContain row.ints(DetailKeys.UNIQUE_ABILITY_ID).single()
                    }
                }
            }
        }
    })

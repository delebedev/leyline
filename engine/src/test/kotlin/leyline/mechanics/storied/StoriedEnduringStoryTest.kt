package leyline.mechanics.storied

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.game.annotations.AnnotationConstants
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.detailInt
import leyline.testkit.detailString
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

private const val SEAT = 1
private const val STORIED_THRESHOLD = 3
private const val ENDURING_STORY_PROMPT = 186

private val STORIED_GAIN_PUZZLE =
    """
    [metadata]
    Name:Storied enduring story gain
    Goal:Demo
    Turns:3
    Difficulty:Easy
    Description:Ornithopter is the third qualifying permanent; two Shocks then remove both storied permanents.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanbattlefield=Thorin Oakenshield;Dáin, Lord of the Iron Hills;Mountain;Mountain
    humanhand=Ornithopter;Shock;Shock
    humanlibrary=Mountain;Mountain;Mountain
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

private val STORIED_CONTROL_PUZZLE =
    """
    [metadata]
    Name:Storied below the threshold
    Goal:Demo
    Turns:3
    Difficulty:Easy
    Description:Ornithopter is only the second qualifying permanent.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanbattlefield=Thorin Oakenshield;Mountain
    humanhand=Ornithopter
    humanlibrary=Mountain;Mountain;Mountain
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

private fun AnnotationInfo.isStoriedCount(): Boolean =
    AnnotationType.AbilityWordActive in typeList && detailString("AbilityWordName") == "Storied"

private fun AnnotationInfo.isEnduringStory(type: AnnotationType): Boolean =
    type in typeList && detailInt("DesignationType") == AnnotationConstants.DESIGNATION_TYPE_ENDURING_STORY

private fun AnnotationInfo.hasDetail(key: String): Boolean = detailsList.any { it.key == key }

private fun List<GREToClientMessage>.gsms() = filter { it.hasGameStateMessage() }.map { it.gameStateMessage }

class StoriedEnduringStoryTest :
    SessionTest({

        session(
            "the third qualifying permanent gives the enduring story, which stays after the storied permanents leave",
            puzzle = STORIED_GAIN_PUZZLE,
        ) {
            val thorinIid = human.battlefield.iid("Thorin Oakenshield")
            val dainIid = human.battlefield.iid("Dáin, Lord of the Iron Hills")
            val before =
                bridge
                    .projectionStateSnapshot()
                    .persistentAnnotations.activeAnnotations.values
                    .single { it.isStoriedCount() }
            // protocol: Storied.count
            assertSoftly {
                before.affectorId shouldBe SEAT
                before.affectedIdsList shouldContainExactlyInAnyOrder listOf(thorinIid, dainIid)
                before.detailInt("threshold") shouldBe STORIED_THRESHOLD
                before.detailInt("value") shouldBe 2
                before.hasDetail("Enduring Story") shouldBe false
            }

            val gained =
                after {
                    castSpellByName("Ornithopter") shouldBe true
                    passUntilResolved()
                }
            val gainGsm =
                gained.messages.gsms().single { gsm ->
                    gsm.annotationsList.any { it.isEnduringStory(AnnotationType.GainDesignation) }
                }
            val gain = gainGsm.annotationsList.single { it.isEnduringStory(AnnotationType.GainDesignation) }
            val designation = gainGsm.persistentAnnotationsList.single { it.isEnduringStory(AnnotationType.Designation) }
            val count = gainGsm.persistentAnnotationsList.single { it.isStoriedCount() }
            val ornithopterIid = human.battlefield.iid("Ornithopter")
            val wardGrants =
                bridge
                    .projectionStateSnapshot()
                    .persistentAnnotations.activeAnnotations.values
                    .filter { AnnotationType.AddAbility_af5a in it.typeList && it.affectorId == thorinIid }
            // protocol: Storied.count, Storied.enduring-story
            assertSoftly {
                checkNotNull(bridge.getPlayer(SeatId(SEAT))).hasEnduringStory() shouldBe true
                gain.affectorId shouldBe SEAT
                gain.affectedIdsList shouldBe listOf(SEAT)
                gain.detailsList shouldHaveSize 1
                designation.affectorId shouldBe SEAT
                designation.affectedIdsList shouldBe listOf(SEAT)
                designation.detailInt("PromptMessage") shouldBe ENDURING_STORY_PROMPT
                designation.detailsList shouldHaveSize 2
                count.id shouldBe before.id
                count.detailInt("value") shouldBe STORIED_THRESHOLD
                count.detailInt("Enduring Story") shouldBe 1
                wardGrants.flatMap { it.affectedIdsList }.toSet() shouldBe setOf(thorinIid, dainIid, ornithopterIid)
            }

            val belowThreshold =
                after {
                    castSpellByName("Shock") shouldBe true
                    selectTargets(listOf(thorinIid))
                    passUntilResolved()
                }
            val countBelow =
                bridge
                    .projectionStateSnapshot()
                    .persistentAnnotations.activeAnnotations.values
                    .single { it.isStoriedCount() }
            // protocol: Storied.enduring-story-stays
            assertSoftly {
                countBelow.id shouldBe before.id
                countBelow.affectedIdsList shouldBe listOf(dainIid)
                countBelow.detailInt("value") shouldBe 2
                countBelow.detailInt("Enduring Story") shouldBe 1
                belowThreshold.messages.gsms().flatMap { it.diffDeletedPersistentAnnotationIdsList } shouldNotContain
                    designation.id
            }

            val noStoriedPermanent =
                after {
                    castSpellByName("Shock") shouldBe true
                    selectTargets(listOf(dainIid))
                    passUntilResolved()
                }
            val active =
                bridge
                    .projectionStateSnapshot()
                    .persistentAnnotations.activeAnnotations.values
            // protocol: Storied.enduring-story-stays
            assertSoftly {
                checkNotNull(bridge.getPlayer(SeatId(SEAT))).hasEnduringStory() shouldBe true
                active.single { it.isEnduringStory(AnnotationType.Designation) }.id shouldBe designation.id
                active.filter { it.isStoriedCount() }.shouldBeEmpty()
                noStoriedPermanent.messages.gsms().flatMap { it.diffDeletedPersistentAnnotationIdsList } shouldContain
                    before.id
                (belowThreshold.messages + noStoriedPermanent.messages)
                    .gsms()
                    .flatMap { it.annotationsList }
                    .filter {
                        AnnotationType.GainDesignation in it.typeList || AnnotationType.LoseDesignation in it.typeList
                    }.shouldBeEmpty()
                noStoriedPermanent.messages.gsms().flatMap { it.diffDeletedPersistentAnnotationIdsList } shouldNotContain
                    designation.id
            }
        }

        session(
            "two qualifying permanents publish the count at two and no enduring story",
            puzzle = STORIED_CONTROL_PUZZLE,
        ) {
            val thorinIid = human.battlefield.iid("Thorin Oakenshield")
            val slice =
                after {
                    castSpellByName("Ornithopter") shouldBe true
                    passUntilResolved()
                }
            val active =
                bridge
                    .projectionStateSnapshot()
                    .persistentAnnotations.activeAnnotations.values
            val count = active.single { it.isStoriedCount() }
            // protocol: Storied.count
            assertSoftly {
                checkNotNull(bridge.getPlayer(SeatId(SEAT))).hasEnduringStory() shouldBe false
                count.affectorId shouldBe SEAT
                count.affectedIdsList shouldBe listOf(thorinIid)
                count.detailInt("value") shouldBe 2
                count.hasDetail("Enduring Story") shouldBe false
                active.filter { it.isEnduringStory(AnnotationType.Designation) }.shouldBeEmpty()
                slice.messages
                    .gsms()
                    .flatMap { it.annotationsList }
                    .filter { AnnotationType.GainDesignation in it.typeList }
                    .shouldBeEmpty()
                active.filter { AnnotationType.AddAbility_af5a in it.typeList && it.affectorId == thorinIid }.shouldBeEmpty()
            }
        }
    })

package leyline.behavior.annotations.addability

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.game.codes.KeywordGrpIds
import leyline.testkit.BoardTest
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

private val HASTE = checkNotNull(KeywordGrpIds.forKeyword("Haste"))

/** A static keyword grant's row names each recipient's own `uniqueAbilities` slot for the keyword. */
// protocol: AddAbility.unique-ability-slot
class AnthemKeywordSlotTest :
    BoardTest({

        fun AnnotationInfo.ints(key: String) = detailsList.firstOrNull { it.key == key }?.valueInt32List.orEmpty()

        test("an anthem's keyword grant names each creature's own slot for the keyword") {
            val board = startPuzzleAtMain1FromResource("data/puzzles/keyword-grant-source-removal.pzl")
            val ids = board.human.battlefield
            val fervorIid = board.bridge.instanceId(ids.card("Fervor").id)
            val creatures =
                listOf("Cloudshredder Sliver", "Sentinel Sliver", "Healer's Hawk").map { board.bridge.instanceId(ids.card(it).id) }
            val gsm =
                bundleBuilder(board.bridge)
                    .prepareFullState(board.game, 1000)
                    .result.gsm
            val effectIds = gsm.persistentAnnotationsList.flatMap { it.ints(DetailKeys.EFFECT_ID) }.toSet()
            val hasteGrants =
                gsm.persistentAnnotationsList.filter {
                    AnnotationType.AddAbility_af5a in it.typeList &&
                        it.affectorId == fervorIid &&
                        it.ints(DetailKeys.GRPID) == listOf(HASTE)
                }
            assertSoftly {
                hasteGrants.flatMap { it.affectedIdsList }.toSet() shouldBe creatures.toSet()
                for (creatureIid in creatures) {
                    val slot = hasteGrants.single { creatureIid in it.affectedIdsList }.ints(DetailKeys.UNIQUE_ABILITY_ID).single()
                    val hasteSlots =
                        gsm.gameObjectsList
                            .single { it.instanceId == creatureIid }
                            .uniqueAbilitiesList
                            .filter { it.grpId == HASTE }
                            .map { it.id }
                    withClue("creature $creatureIid") {
                        hasteSlots shouldContain slot
                        effectIds shouldNotContain slot
                    }
                }
            }
        }
    })

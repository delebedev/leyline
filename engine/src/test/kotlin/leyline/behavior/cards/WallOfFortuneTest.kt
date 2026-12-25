package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/** After a die is rolled, the player may use a permanent that rerolls dice, or keep the roll. */
class WallOfFortuneTest :
    SessionTest({
        for (rerolls in listOf(true, false)) {
            session(
                if (rerolls) "Wall of Fortune taps to reroll a die" else "declining Wall of Fortune keeps the roll",
                fullControl = true,
                forgeCatalog = true,
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=Growth Spurt
                    humanbattlefield=Wall of Fortune;Forest;Forest
                    humanlibrary=Island;Island;Island
                    ailibrary=Forest;Forest;Forest;Forest
                    """.trimIndent(),
            ) {
                val wall = human.getZone(ZoneType.Battlefield).cards.single { it.name == "Wall of Fortune" }
                val wallId = bridge.instanceId(wall)
                castSpellByName("Growth Spurt") shouldBe true
                selectTargets(listOf(wallId))
                passUntil(maxPasses = 3) { allMessages.any { it.hasSelectNReq() } } shouldBe true

                val dice = allMessages.last { it.hasSelectNReq() }.selectNReq
                assertSoftly {
                    dice.minSel shouldBe 0
                    dice.maxSel shouldBe 1
                    dice.idsCount shouldBe 1
                }
                respondToSelectN(if (rerolls) dice.idsList else emptyList())
                if (rerolls) {
                    // The reroll costs tapping an untapped Wall you control.
                    val tap = allMessages.last { it.hasSelectTargetsReq() }.selectTargetsReq
                    val offered = tap.targetsList.single().targetsList
                    offered.map { it.targetInstanceId } shouldBe listOf(wallId)
                    selectTargets(listOf(wallId))
                }
                passUntil(maxPasses = 3) { game().stack.isEmpty } shouldBe true

                val rows =
                    allMessages
                        .filter { it.hasGameStateMessage() }
                        .flatMap { it.gameStateMessage.annotationsList }
                        .filter { AnnotationType.DieRoll in it.typeList }
                assertSoftly {
                    // A rerolled die is one row, with the number the spell used.
                    rows.map { it.detailInt(DetailKeys.RESULT) } shouldBe listOf(wall.netPower)
                    wall.isTapped shouldBe rerolls
                    human.numRollsThisTurn shouldBe if (rerolls) 2 else 1
                    wall.netPower shouldBeInRange 1..6
                    "Growth Spurt" should beInGraveyardOf(human)
                }
            }
        }
    })

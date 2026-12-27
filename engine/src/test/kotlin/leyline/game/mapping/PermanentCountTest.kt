package leyline.game.mapping

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.testkit.Board
import leyline.testkit.BoardTest
import leyline.testkit.detailInt
import leyline.testkit.detailString
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

private fun Board.counts(name: String) =
    bridge.projectionStateSnapshot().persistentAnnotations.activeAnnotations.values.filter {
        AnnotationType.AbilityWordActive in it.typeList && it.detailString("AbilityWordName") == name
    }

// protocol: AbilityWordActive.permanent-count
private fun AnnotationInfo.checkCount(
    source: Int,
    amount: Int,
) {
    assertSoftly {
        affectorId shouldBe source
        affectedIdsList shouldBe listOf(source)
        detailsList.map { it.key }.toSet() shouldBe setOf("AbilityWordName", "value", "AbilityGrpId")
        detailInt("value") shouldBe amount
        detailInt("AbilityGrpId") shouldBeGreaterThan 0
    }
}

class PermanentCountTest :
    BoardTest({
        test("life gained and lost stay separate on one end-step ability until the turn changes") {
            val board =
                startWithBoard { game, human, ai ->
                    game.phaseHandler.playerTurn = human
                    addCard("Betor, Ancestor's Voice", human, ZoneType.Battlefield)
                    addCard("The Mycotyrant", human, ZoneType.Battlefield)
                    addCard("The Mycotyrant", ai, ZoneType.Battlefield)
                }
            val betor = board.human.battlefield.card("Betor, Ancestor's Voice")
            val id = board.instanceId(betor.id)
            board.stateOnlyDiff()
            val lost = board.counts("LifeLostThisTurn").single()
            val gained = board.counts("LifeGainedThisTurn").single()
            lost.checkCount(id, 0)
            gained.checkCount(id, 0)
            gained.detailInt("AbilityGrpId") shouldBe lost.detailInt("AbilityGrpId")
            val change =
                board.snapshotDiff {
                    board.human.lifeLostThisTurn = 3
                    board.human.lifeGainedThisTurn = 1
                    board.human.descended = 2
                }
            // protocol: AbilityWordActive.update-in-place
            change.persistentAnnotationsList.single { it.id == lost.id }.checkCount(id, 3)
            change.persistentAnnotationsList.single { it.id == gained.id }.checkCount(id, 1)
            val mycotyrant = board.human.battlefield.card("The Mycotyrant")
            val descended = board.counts("TimesDescendedThisTurn").single()
            descended.checkCount(board.instanceId(mycotyrant.id), 2)
            val next = board.snapshotDiff { board.game.phaseHandler.playerTurn = board.ai }
            for (old in listOf(lost, gained, descended)) next.diffDeletedPersistentAnnotationIdsList shouldContain old.id
            board.counts("TimesDescendedThisTurn").single().checkCount(
                board.instanceId(
                    board.ai.battlefield
                        .card("The Mycotyrant")
                        .id,
                ),
                0,
            )
        }

        test("Infusion still omits its helper at zero and updates it in place while active") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Poisoner's Apprentice", human, ZoneType.Battlefield)
                }
            val name = "LifeGainedThisTurn"
            board.stateOnlyDiff()
            board.counts(name).size shouldBe 0
            board.snapshotDiff { board.human.lifeGainedThisTurn = 1 }
            val first = board.counts(name).single()
            val diff = board.snapshotDiff { board.human.lifeGainedThisTurn = 3 }
            diff.persistentAnnotationsList.single { it.id == first.id }.detailInt("value") shouldBe 3
            val cleared = board.snapshotDiff { board.human.lifeGainedThisTurn = 0 }
            cleared.diffDeletedPersistentAnnotationIdsList shouldContain first.id
        }

        test("the controller's permanents feed mana, token and cast abilities") {
            val board =
                startWithBoard { _, human, ai ->
                    addCard("The Notary Hobbits", human, ZoneType.Battlefield)
                    addCard("Hei Bai, Forest Guardian", human, ZoneType.Battlefield)
                    addCard("Breaker of Creation", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Forest", ai, ZoneType.Battlefield)
                    addCard("Delighted Halfling", ai, ZoneType.Battlefield)
                    addCard("Delighted Halfling", human, ZoneType.Hand)
                }
            board.stateOnlyDiff()

            fun id(name: String) =
                board.instanceId(
                    board.human.battlefield
                        .card(name)
                        .id,
                )
            val hobbits = board.counts("NumberOfHalflingsYouControl").single()
            hobbits.checkCount(id("The Notary Hobbits"), 1)
            board.counts("NumberOfLegendaryEnchantmentsYouControl").single().checkCount(id("Hei Bai, Forest Guardian"), 0)
            board.counts("NumberOfColorlessPermanents").single().checkCount(id("Breaker of Creation"), 2)
            val diff = board.snapshotDiff { board.game.action.moveToPlay(board.human.hand.card("Delighted Halfling"), null, null) }
            diff.diffDeletedPersistentAnnotationIdsList shouldNotContain hobbits.id
            diff.persistentAnnotationsList.single { it.id == hobbits.id }.checkCount(id("The Notary Hobbits"), 2)
            val removed = board.snapshotDiff { board.game.action.moveToGraveyard(board.human.battlefield.card("The Notary Hobbits"), null) }
            removed.diffDeletedPersistentAnnotationIdsList shouldContain hobbits.id
            board.counts("NumberOfHalflingsYouControl").size shouldBe 0
        }

        test("the first diff after a control change counts for the new controller despite a stale activator") {
            val board =
                startWithBoard { _, human, ai ->
                    addCard("The Notary Hobbits", human, ZoneType.Battlefield)
                    addCard("Delighted Halfling", ai, ZoneType.Battlefield)
                }
            val card = board.human.battlefield.card("The Notary Hobbits")
            val mana = card.manaAbilities.single()
            val iid = board.instanceId(card.id)
            board.stateOnlyDiff()
            val first = board.counts("NumberOfHalflingsYouControl").single()
            first.checkCount(iid, 1)

            val changed =
                board.snapshotDiff {
                    mana.activatingPlayer = board.human
                    card.addTempController(board.ai, board.game.nextTimestamp)
                    board.game.action.controllerChangeZoneCorrection(card)
                    mana.activatingPlayer shouldBe board.human
                }
            val update = changed.persistentAnnotationsList.singleOrNull { it.id == first.id }
            assertSoftly {
                card.controller shouldBe board.ai
                changed.diffDeletedPersistentAnnotationIdsList shouldNotContain first.id
                update?.detailInt("value") shouldBe 2
                update?.detailInt("AbilityGrpId") shouldBe first.detailInt("AbilityGrpId")
            }
        }
    })

package leyline.board.zones

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import leyline.game.annotations.AnnotationBuilder
import leyline.game.annotations.AnnotationOrderEnforcer
import leyline.game.codes.DetailKeys
import leyline.game.grp
import leyline.game.iid
import leyline.game.mapping.ZoneIds
import leyline.game.sid
import leyline.testkit.BoardTest
import leyline.testkit.annotation
import leyline.testkit.detailInt
import leyline.testkit.detailIntList
import leyline.testkit.humanPlayer
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/** Library shuffles rename every card in the library, including cards that just entered it. */
class ShuffleIdentityTest :
    BoardTest({
        test("shuffle — remaps library identities") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Library)
                    addCard("Forest", human, ZoneType.Library)
                }

            val gsm = board.snapshotDiff { board.game.humanPlayer.shuffle(null) }

            val shuffle = gsm.annotation(AnnotationType.Shuffle)
            val oldIds = shuffle.detailIntList("OldIds")
            val newIds = shuffle.detailIntList("NewIds")
            val projectedLibraryIds =
                board.game.humanPlayer
                    .getZone(ZoneType.Library)
                    .cards
                    .map { board.bridge.instanceId(it.id) }
            assertSoftly {
                shuffle.affectorId shouldBe 0
                oldIds.size shouldBe 2
                newIds.size shouldBe 2
                oldIds.toSet().intersect(newIds.toSet()) shouldBe emptySet()
                projectedLibraryIds shouldBe newIds
            }
        }

        // protocol: Shuffle.library-lists-remaining, Shuffle.arrival-retired
        test("shuffle — cards that entered the library in the same diff keep no identity there") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Library)
                    addCard("Forest", human, ZoneType.Library)
                    addCard("Grizzly Bears", human, ZoneType.Graveyard)
                    addCard("Llanowar Elves", human, ZoneType.Battlefield)
                }
            val human = board.game.humanPlayer
            val arrivals = listOf("Grizzly Bears", "Llanowar Elves").map { name -> human.allCards.single { it.name == name } }

            val gsm =
                board.snapshotDiff {
                    arrivals.forEach { board.game.action.moveToLibrary(it, 0, null, null) }
                    human.shuffle(null)
                }

            val shuffle = gsm.annotation(AnnotationType.Shuffle)
            val oldIds = shuffle.detailIntList("OldIds")
            val newIds = shuffle.detailIntList("NewIds")
            val transfers =
                gsm.annotationsList.filter {
                    AnnotationType.ZoneTransfer_af5a in it.typeList && it.detailInt(DetailKeys.ZONE_DEST) == ZoneIds.P1_LIBRARY
                }
            val arrivalIds = transfers.map { it.affectedIdsList.single() }
            val library = gsm.zonesList.single { it.zoneId == ZoneIds.P1_LIBRARY }.objectInstanceIdsList
            val identifiedInLibrary =
                gsm.gameObjectsList.filter { it.zoneId == ZoneIds.P1_LIBRARY && it.grpId != 0 }.map { it.instanceId }
            assertSoftly {
                transfers.size shouldBe 2
                arrivalIds.forEach { oldIds shouldContain it }
                arrivalIds.forEach { library shouldNotContain it }
                transfers.forEach { gsm.annotationsList.indexOf(it) shouldBeLessThan gsm.annotationsList.indexOf(shuffle) }
                oldIds.size shouldBe 4
                newIds shouldBe library
                identifiedInLibrary.intersect(newIds.toSet()) shouldBe emptySet()
            }

            val next = board.stateOnlyDiff()
            assertSoftly {
                arrivalIds.forEach { next.diffDeletedInstanceIdsList shouldContain it }
                next.gameObjectsList.map { it.instanceId }.intersect(arrivalIds.toSet()) shouldBe emptySet()
            }
        }

        // protocol: Shuffle.library-lists-remaining
        test("shuffle — a library shuffled twice in one diff lists the last shuffle's ids") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Library)
                    addCard("Forest", human, ZoneType.Library)
                    addCard("Grizzly Bears", human, ZoneType.Graveyard)
                }
            val human = board.game.humanPlayer
            val bears = human.allCards.single { it.name == "Grizzly Bears" }

            val gsm =
                board.snapshotDiff {
                    human.shuffle(null)
                    board.game.action.moveToLibrary(bears, 0, null, null)
                    human.shuffle(null)
                }

            val shuffles = gsm.annotationsList.filter { AnnotationType.Shuffle in it.typeList }
            val library = gsm.zonesList.single { it.zoneId == ZoneIds.P1_LIBRARY }.objectInstanceIdsList
            val next = board.stateOnlyDiff()
            assertSoftly {
                shuffles.size shouldBe 2
                library shouldBe shuffles.last().detailIntList("NewIds")
                library shouldContain board.instanceId(bears.id)
                next.diffDeletedInstanceIdsList.intersect(library.toSet()) shouldBe emptySet()
            }
        }

        // protocol: Shuffle.library-lists-remaining, Shuffle.arrival-retired
        test("a resolving card shuffled in twice plays its arrival, then both shuffles in rename order") {
            val start = AnnotationBuilder.resolutionStart(500.iid, 123.grp)
            val first = AnnotationBuilder.shuffle(1.sid, listOf(600, 10), listOf(601, 11), 500.iid)
            val second = AnnotationBuilder.shuffle(1.sid, listOf(601, 11), listOf(602, 12), 500.iid)
            val complete = AnnotationBuilder.resolutionComplete(500.iid, 123.grp)
            val changed = AnnotationBuilder.objectIdChanged(500.iid, 600.iid, 500.iid)
            val arrival = AnnotationBuilder.zoneTransfer(600.iid, ZoneIds.STACK, ZoneIds.P1_LIBRARY, "Resolve", affectorId = 500.iid)

            AnnotationOrderEnforcer.enforce(listOf(start, first, second, complete, changed, arrival)) shouldBe
                listOf(start, complete, changed, arrival, first, second)
        }
    })

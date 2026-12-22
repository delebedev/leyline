package leyline.session.zones

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.detailIntList
import leyline.testkit.detailString
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

class LibraryArrivalShuffleTest :
    SessionTest({
        // protocol: Shuffle.separate-gsm, Shuffle.arrival-retired
        session(
            "a card shuffled into its library arrives in one diff and is shuffled in the next",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Elixir of Immortality;Plains;Plains
                humangraveyard=Grizzly Bears
                humanlibrary=Swamp;Island;Forest;Mountain;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val priorLibrary =
                accumulator.zones
                    .getValue(ZoneIds.P1_LIBRARY)
                    .objectInstanceIdsList
                    .toList()
            val start = messageSnapshot()
            activateAbility("Elixir of Immortality").shouldBeTrue()
            passUntil(maxPasses = 6) { human.getZone(ZoneType.Graveyard).cards.isEmpty() && human.life == 25 }.shouldBeTrue()

            val states = messagesSince(start).gameStateMessages()
            val shuffleIndex =
                states.indexOfFirst { gsm -> gsm.annotationsList.any { AnnotationType.Shuffle in it.typeList } }
            val shuffleState = states[shuffleIndex]
            val arrivalState = states[shuffleIndex - 1]
            val shuffle = shuffleState.annotationsList.single { AnnotationType.Shuffle in it.typeList }
            val arrivals =
                arrivalState.annotationsList.filter {
                    AnnotationType.ZoneTransfer_af5a in it.typeList && it.detailInt("zone_dest") == ZoneIds.P1_LIBRARY
                }
            val arrivalIds = arrivals.flatMap { it.affectedIdsList }
            val arrivalLibrary = arrivalState.zonesList.single { it.zoneId == ZoneIds.P1_LIBRARY }.objectInstanceIdsList

            assertSoftly {
                arrivals.size shouldBe 2
                arrivalState.annotationsList.none { AnnotationType.Shuffle in it.typeList }.shouldBeTrue()
                arrivalLibrary shouldContainAll arrivalIds
                arrivalLibrary.filterNot { it in arrivalIds } shouldBe priorLibrary
                shuffleState.prevGameStateId shouldBe arrivalState.gameStateId
                shuffleState.annotationsList.none { AnnotationType.ZoneTransfer_af5a in it.typeList }.shouldBeTrue()
                shuffle.detailIntList("OldIds") shouldContainAll arrivalIds
                shuffle.affectorId shouldBe
                    arrivalState.annotationsList.single { AnnotationType.ResolutionStart in it.typeList }.affectorId
                val shuffledLibrary = shuffleState.zonesList.single { it.zoneId == ZoneIds.P1_LIBRARY }.objectInstanceIdsList
                shuffledLibrary shouldBe shuffle.detailIntList("NewIds")
                arrivalIds.forEach { shuffledLibrary shouldNotContain it }
                shuffleState.diffDeletedInstanceIdsList shouldContainAll arrivalIds
            }
        }

        // protocol: Shuffle.arrival-retired
        session(
            "a spell that moves after its shuffle keeps the arrival and the shuffle in one diff",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Mnemonic Nexus
                humanbattlefield=Island;Island;Island;Island
                humangraveyard=Grizzly Bears
                humanlibrary=Swamp;Swamp;Swamp
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val start = messageSnapshot()
            castSpellByName("Mnemonic Nexus").shouldBeTrue()
            passUntil(maxPasses = 6) { human.getZone(ZoneType.Graveyard).cards.map { it.name } == listOf("Mnemonic Nexus") }
                .shouldBeTrue()

            val shuffleState =
                messagesSince(start).gameStateMessages().single { gsm ->
                    gsm.annotationsList.any { AnnotationType.Shuffle in it.typeList && 1 in it.affectedIdsList }
                }
            val arrival =
                shuffleState.annotationsList.single {
                    AnnotationType.ZoneTransfer_af5a in it.typeList && it.detailInt("zone_dest") == ZoneIds.P1_LIBRARY
                }
            val shuffle = shuffleState.annotationsList.first { AnnotationType.Shuffle in it.typeList && 1 in it.affectedIdsList }
            assertSoftly {
                shuffle.detailIntList("OldIds") shouldContain arrival.affectedIdsList.single()
                shuffleState.zonesList.single { it.zoneId == ZoneIds.P1_LIBRARY }.objectInstanceIdsList shouldBe
                    shuffle.detailIntList("NewIds")
            }
        }

        // protocol: Shuffle.redraw, Shuffle.unpaired, ZoneTransfer.library-put
        session(
            "a permanent shuffled into its library and drawn back arrives, is renamed and is then drawn",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Gandalf, Wandering Wizard;Island;Island;Island;Island;Island;Island
                humanlibrary=Swamp;Swamp
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val gandalf = human.battlefield.iid("Gandalf, Wandering Wizard")
            val start = messageSnapshot()
            activateAbility("Gandalf, Wandering Wizard").shouldBeTrue()
            passUntil(maxPasses = 6) { human.getZone(ZoneType.Hand).size() == 3 }.shouldBeTrue()

            val resolution =
                messagesSince(start).gameStateMessages().single { gsm ->
                    gsm.annotationsList.any { AnnotationType.Shuffle in it.typeList }
                }
            val rows = resolution.annotationsList
            val shuffle = rows.single { AnnotationType.Shuffle in it.typeList }
            val transfers = rows.filter { AnnotationType.ZoneTransfer_af5a in it.typeList }
            val arrival = transfers.first()
            val draws = transfers.drop(1)
            val renames = rows.filter { AnnotationType.ObjectIdChanged in it.typeList }
            val drawnFrom = renames.drop(1).map { it.detailInt("orig_id") }
            val abilityIid = rows.single { AnnotationType.ResolutionStart in it.typeList }.affectorId

            assertSoftly {
                renames.first().detailInt("orig_id") shouldBe gandalf
                renames.first().detailInt("new_id") shouldBe arrival.affectedIdsList.single()
                arrival.detailInt("zone_src") shouldBe ZoneIds.BATTLEFIELD
                arrival.detailInt("zone_dest") shouldBe ZoneIds.P1_LIBRARY
                arrival.detailString("category") shouldBe "Put"
                draws.map { it.detailString("category") } shouldBe List(3) { "Draw" }
                shuffle.detailIntList("OldIds") shouldContain arrival.affectedIdsList.single()
                shuffle.detailIntList("OldIds") shouldBe shuffle.detailIntList("OldIds").sorted()
                drawnFrom shouldBe shuffle.detailIntList("NewIds")
                (listOf(arrival, shuffle) + draws).map { it.affectorId }.distinct() shouldBe listOf(abilityIid)
                rows.indexOf(arrival) shouldBeLessThan rows.indexOf(shuffle)
                rows.indexOf(shuffle) shouldBeLessThan rows.indexOf(renames[1])
                rows.indexOf(draws.last()) shouldBeLessThan
                    rows.indexOfFirst { AnnotationType.ResolutionComplete in it.typeList }
                rows.count { AnnotationType.ResolutionStart in it.typeList } shouldBe 1
                resolution.zonesList.single { it.zoneId == ZoneIds.P1_LIBRARY }.objectInstanceIdsList shouldBe emptyList()
            }
        }

        // protocol: Shuffle.redraw, Shuffle.unpaired, Shuffle.library-lists-remaining, ZoneTransfer.library-put
        session(
            "a wheel shuffles both players' hands and graveyards in and draws some of them back",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Timetwister;Forest;Forest
                humanbattlefield=Island;Island;Island
                humangraveyard=Grizzly Bears
                humanlibrary=Swamp;Swamp;Swamp;Swamp;Swamp
                aihand=Plains;Plains
                aigraveyard=Grizzly Bears
                ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val start = messageSnapshot()
            castSpellByName("Timetwister").shouldBeTrue()
            passUntil(maxPasses = 6) { human.getZone(ZoneType.Hand).size() == 7 }.shouldBeTrue()

            val resolution =
                messagesSince(start).gameStateMessages().single { gsm ->
                    gsm.annotationsList.any { AnnotationType.Shuffle in it.typeList }
                }
            val rows = resolution.annotationsList
            assertSoftly {
                for (seat in 1..2) {
                    val library = ZoneIds.libraryOf(seat)
                    val shuffle = rows.single { AnnotationType.Shuffle in it.typeList && seat in it.affectedIdsList }
                    val newIds = shuffle.detailIntList("NewIds")
                    val transfers = rows.filter { AnnotationType.ZoneTransfer_af5a in it.typeList }
                    val arrivals = transfers.filter { it.detailInt("zone_dest") == library }
                    val draws = transfers.filter { it.detailInt("zone_src") == library }
                    val drawnFrom =
                        draws.map { draw ->
                            rows
                                .single {
                                    AnnotationType.ObjectIdChanged in it.typeList &&
                                        it.detailInt("new_id") == draw.affectedIdsList.single()
                                }.detailInt("orig_id")
                        }
                    arrivals.map { it.detailString("category") } shouldBe List(3) { "Put" }
                    draws.map { it.detailString("category") } shouldBe List(7) { "Draw" }
                    shuffle.detailIntList("OldIds") shouldContainAll arrivals.map { it.affectedIdsList.single() }
                    newIds shouldContainAll drawnFrom
                    resolution.zonesList.single { it.zoneId == library }.objectInstanceIdsList shouldBe newIds - drawnFrom.toSet()
                    arrivals.maxOf(rows::indexOf) shouldBeLessThan rows.indexOf(shuffle)
                    rows.indexOf(shuffle) shouldBeLessThan draws.minOf(rows::indexOf)
                }
            }
        }

        // protocol: Shuffle.redraw
        session(
            "a card reordered in its library, shuffled and drawn makes only the draw's move",
            turns = 4,
            puzzle =
                """
                ActivePlayer=AI
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanlibrary=Swamp;Swamp;Swamp;Swamp;Swamp;Swamp
                aihand=Ponder
                aibattlefield=Island
                ailibrary=Ulamog, the Infinite Gyre;Ulamog, the Infinite Gyre;Ulamog, the Infinite Gyre;Emrakul, the Aeons Torn;Emrakul, the Aeons Torn;Emrakul, the Aeons Torn;Emrakul, the Aeons Torn;Emrakul, the Aeons Torn
                """.trimIndent(),
        ) {
            passUntil { ai.getZone(ZoneType.Graveyard).cards.any { it.name == "Ponder" } && game().stack.isEmpty }.shouldBeTrue()
            // Ponder reorders the three Ulamogs on top; the AI needs a larger library to cast it.
            ai.getZone(ZoneType.Hand).cards.map { it.name } shouldBe listOf("Ulamog, the Infinite Gyre")

            val rows =
                allMessages
                    .gameStateMessages()
                    .single { gsm -> gsm.annotationsList.any { AnnotationType.Shuffle in it.typeList } }
                    .annotationsList
            val shuffle = rows.single { AnnotationType.Shuffle in it.typeList }
            val draw =
                rows.single {
                    AnnotationType.ZoneTransfer_af5a in it.typeList &&
                        ZoneIds.P2_LIBRARY in listOf(it.detailInt("zone_src"), it.detailInt("zone_dest"))
                }
            val drawRename =
                rows.single {
                    AnnotationType.ObjectIdChanged in it.typeList && it.detailInt("new_id") == draw.affectedIdsList.single()
                }
            assertSoftly {
                draw.detailString("category") shouldBe "Draw"
                shuffle.detailIntList("NewIds") shouldContain drawRename.detailInt("orig_id")
                rows.indexOf(shuffle) shouldBeLessThan rows.indexOf(drawRename)
            }
        }
    })

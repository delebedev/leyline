package leyline.session.zones

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.detailIntList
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
                arrivalLibrary.take(arrivalIds.size) shouldContainExactlyInAnyOrder arrivalIds
                arrivalLibrary.drop(arrivalIds.size) shouldBe priorLibrary
                shuffleState.prevGameStateId shouldBe arrivalState.gameStateId
                shuffleState.annotationsList.none { AnnotationType.ZoneTransfer_af5a in it.typeList }.shouldBeTrue()
                shuffle.detailIntList("OldIds") shouldContainAll arrivalIds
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
    })

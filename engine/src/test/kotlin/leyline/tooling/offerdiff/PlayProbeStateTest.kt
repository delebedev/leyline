package leyline.tooling.offerdiff

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import leyline.UnitTag
import java.io.File

class PlayProbeStateTest :
    FunSpec({
        tags(UnitTag)

        test("a state line names the card, its modifiers, its zone, companions and setup plays") {
            val state =
                PlayProbeState
                    .parse(
                        listOf(
                            "# comment",
                            "Snow-Covered Forest|Tapped :: hand :: humanhand=Topsoil Turner :: " +
                                "humanlibrary=Lightning Bolt; Brainstorm :: first=Topsoil Turner",
                        ),
                    ).single()
            assertSoftly {
                state.card shouldBe "Snow-Covered Forest"
                state.zone shouldBe ZoneType.Hand
                state.cardTags shouldContainExactly listOf("Tapped")
                state.companions shouldContainExactly
                    listOf("humanhand" to listOf("Topsoil Turner"), "humanlibrary" to listOf("Lightning Bolt", "Brainstorm"))
                state.first shouldContainExactly listOf("Topsoil Turner")
                state.zoneLabel shouldBe
                    "Hand with self=Tapped, humanhand=Topsoil Turner, humanlibrary=Lightning Bolt;Brainstorm, first=Topsoil Turner"
            }
        }

        test("a line without a zone or with an unknown puzzle key is rejected") {
            shouldThrow<IllegalArgumentException> { PlayProbeState.parse(listOf("Grizzly Bears")) }
            shouldThrow<IllegalArgumentException> { PlayProbeState.parse(listOf("Grizzly Bears :: hand :: humandeck=Island")) }
        }

        test(
            "companions go on top of their zone, a zone the board lacks is added, libraries are padded and the game outlasts the next turn",
        ) {
            val lines =
                PlayProbeState(
                    "Imposter Mech",
                    ZoneType.Hand,
                    companions =
                        listOf(
                            "humanlibrary" to listOf("Lightning Bolt"),
                            "aihand" to listOf("Shock"),
                        ),
                ).puzzle(counters = null)
                    .lines()
            assertSoftly {
                lines.single { it.startsWith("humanlibrary=") }.substringAfter('=').split(';') shouldBe
                    listOf("Lightning Bolt") + List(19) { "Island" }
                lines
                    .single { it.startsWith("ailibrary=") }
                    .substringAfter('=')
                    .split(';')
                    .size shouldBe 20
                lines shouldContain "aihand=Shock"
                lines.single { it.startsWith("humanhand=") } shouldContain "Imposter Mech"
                lines.single { it.startsWith("Turns:") } shouldBe "Turns:20"
            }
        }

        test("modifiers stay on the card under test and a fixture of the same name steps aside") {
            val battlefield =
                PlayProbeState("Forest", ZoneType.Battlefield, cardTags = listOf("Id:900"))
                    .puzzle(counters = null)
                    .lines()
                    .single { it.startsWith("humanbattlefield=") }
                    .substringAfter('=')
                    .split(';')
            assertSoftly {
                battlefield shouldContain "Forest|Id:900"
                battlefield.count { it == "Forest" } shouldBe 0
                battlefield shouldContain "Snow-Covered Forest"
            }
        }

        test("an exception's key names its root cause and the frame it came from, without build-specific suffixes") {
            val root =
                IllegalStateException("boom").apply {
                    stackTrace = arrayOf(StackTraceElement("leyline.a.Owner\$leyline_engine", "freeze-qqN-aRk", null, 1))
                }
            CardPoolPlayProbe.exceptionDetail(RuntimeException(root)) shouldBe "java.lang.IllegalStateException leyline.a.Owner.freeze"
        }

        test("the checked-in states parse") {
            PlayProbeState.parse(File("../data/offer-diff-pool/play-states.txt").readLines()).size shouldBe
                File("../data/offer-diff-pool/play-states.txt").readLines().count { it.isNotBlank() && !it.startsWith("#") }
        }
    })

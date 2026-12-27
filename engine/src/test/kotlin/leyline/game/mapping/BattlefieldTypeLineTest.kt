package leyline.game.mapping

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.SubType
import wotc.mtgo.gre.external.messaging.Messages.SuperType

class BattlefieldTypeLineTest :
    SessionTest({
        val board =
            """
            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Grizzly Bears;Plains;Plains;Plains;Island;Island;Island;Forest;Forest
            humanlibrary=Forest;Forest;Forest
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        for (aura in listOf("Minimus Containment", "In Bolas's Clutches")) {
            session(
                "$aura changes the type line until the Aura leaves",
                puzzle = "$board\nhumanhand=$aura;Disenchant",
            ) {
                val bear = human.battlefield.iid("Grizzly Bears")
                castSpellByName(aura).shouldBeTrue()
                selectTargets(listOf(bear))
                passUntilResolved()
                val changed = accumulator.objects.getValue(bear)
                if (aura == "Minimus Containment") {
                    changed.cardTypesList shouldBe listOf(CardType.Artifact_a80b)
                    changed.subtypesList shouldBe listOf(SubType.Treasure_a8d0)
                } else {
                    changed.superTypesList shouldBe listOf(SuperType.Legendary)
                }
                castSpellByName("Disenchant").shouldBeTrue()
                selectTargets(listOf(human.battlefield.iid(aura)))
                passUntilResolved()
                val restored = accumulator.objects.getValue(bear)
                assertSoftly {
                    restored.cardTypesList shouldBe listOf(CardType.Creature)
                    restored.subtypesList shouldBe listOf(SubType.Bear)
                    restored.superTypesCount shouldBe 0
                }
            }
        }

        session("Thermal Flux adds Snow without replacing the creature subtype", puzzle = "$board\nhumanhand=Thermal Flux") {
            val bear = human.battlefield.iid("Grizzly Bears")
            val options = castSpellUntilCastingTimeOptionsReq("Thermal Flux").getCastingTimeOptionReq(0).modalReq
            respondModalChoice(listOf(options.modalOptionsList.first().grpId))
            selectTargets(listOf(bear))
            passUntilResolved()
            human.battlefield
                .card("Grizzly Bears")
                .type.isSnow
                .shouldBeTrue()
            val snow = accumulator.objects.getValue(bear)
            snow.superTypesList shouldBe listOf(SuperType.Snow_a672)
            snow.subtypesList shouldBe listOf(SubType.Bear)
        }

        session("a copy with a replacement creature type keeps its own type", puzzle = "$board\nhumanhand=Croaking Counterpart") {
            val bear = human.battlefield.iid("Grizzly Bears")
            castSpellByName("Croaking Counterpart").shouldBeTrue()
            selectTargets(listOf(bear))
            passUntilResolved()
            val copy = human.getZone(ZoneType.Battlefield).cards.single { it.isToken }
            assertSoftly {
                copy.type.hasSubtype("Frog").shouldBeTrue()
                accumulator.objects.getValue(human.battlefield.iid(copy)).subtypesList shouldBe listOf(SubType.Frog)
                accumulator.objects.getValue(bear).subtypesList shouldBe listOf(SubType.Bear)
            }
        }
    })

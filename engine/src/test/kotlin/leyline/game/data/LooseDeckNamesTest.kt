package leyline.game.data

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import leyline.UnitTag

class LooseDeckNamesTest :
    FunSpec({
        tags(UnitTag)

        val names =
            LooseDeckNames(
                listOf(
                    listOf("Waste Land", "Wasteland", "Lightning Bolt", "Lim-Dûl the Necromancer", "Fireborn Again").map { it to it },
                    listOf(
                        "Waste-Land" to "Desert Survey",
                        "Lightning Bolt" to "Emeritus of Conflict",
                        "Easy Pickings" to "Glóin the Mighty",
                        "Twin Face" to "First Card",
                        "Twin-Face" to "Second Card",
                        "Fire-Born, Again" to "Phoenix Card",
                    ),
                ),
            )

        test("a key two card names share stays unresolved instead of using a face with the same key") {
            names.parentName("wasteland!").shouldBeNull()
        }

        test("a card name outranks a face name with the same key") {
            names.parentName("lightning bolt.") shouldBe "Lightning Bolt"
        }

        test("a face or flavor name resolves when no card name has its key") {
            assertSoftly {
                names.parentName("Easy pickings") shouldBe "Glóin the Mighty"
                names.parentName("Lim-Dul the Necromancer") shouldBe "Lim-Dûl the Necromancer"
                names.parentName("twinface").shouldBeNull()
            }
        }

        test("a comma or dash the entry writes must appear in the matched name") {
            assertSoftly {
                names.parentName("Lim Dul the Necromancer") shouldBe "Lim-Dûl the Necromancer"
                names.parentName("Lim-Dul, the Necromancer").shouldBeNull()
            }
        }

        test("a card name lacking the entry's comma or dash defers to a face name that has it") {
            assertSoftly {
                names.parentName("Fire-Born, Again") shouldBe "Phoenix Card"
                names.parentName("Fireborn again") shouldBe "Fireborn Again"
            }
        }
    })

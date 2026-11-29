package leyline.bridge.interaction

import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.spellability.AbilitySub
import forge.game.spellability.AlternativeCost
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.bootstrap.GameBootstrap

class SpellAbilityShapesTest :
    FunSpec({
        tags(UnitTag)
        beforeSpec { GameBootstrap.initializeCardDatabase(quiet = true) }

        test("hand-to-exile choices follow the card text, not the transfer parameters") {
            val params = mapOf("Origin" to "Hand", "Destination" to "Exile", "Chooser" to "You")

            fun abilityFor(
                text: String,
                extra: Map<String, String> = emptyMap(),
            ): AbilitySub {
                val card = Card(7, null).apply { oracleText = text }
                return AbilitySub(ApiType.ChangeZone, card, null, params + extra)
            }

            assertSoftly {
                SpellAbilityShapes.isPrivateHandLook(
                    abilityFor("When this creature enters, look at target opponent's hand. You may exile a nonland card from it."),
                ) shouldBe true
                SpellAbilityShapes.isPrivateHandLook(
                    abilityFor("When this creature enters, target opponent reveals their hand and you choose a nonland card from it."),
                ) shouldBe false
                SpellAbilityShapes.isPrivateHandLook(
                    abilityFor("look at target opponent's hand.", mapOf("Origin" to "Library")),
                ) shouldBe false
            }
        }

        test("paid cost alternatives do not grant a casting permission") {
            for (cost in listOf(AlternativeCost.Evoke, AlternativeCost.Warp, AlternativeCost.Foretold)) {
                val ability = AbilitySub(ApiType.Draw, Card(7, null), null, emptyMap())
                ability.setAlternativeCost(cost)
                SpellAbilityShapes.usesCostOnlyCastingOption(ability) shouldBe true
            }
        }

        test("permission alternatives and ordinary casting keep the permission route") {
            SpellAbilityShapes.usesCostOnlyCastingOption(null) shouldBe false
            for (cost in listOf(null, AlternativeCost.Madness, AlternativeCost.Flashback)) {
                val ability = AbilitySub(ApiType.Draw, Card(7, null), null, emptyMap())
                ability.setAlternativeCost(cost)
                SpellAbilityShapes.usesCostOnlyCastingOption(ability) shouldBe false
            }
        }

        test("library zone changes split into searches and choices without searching") {
            fun changeZone(params: Map<String, String>) = AbilitySub(ApiType.ChangeZone, Card(7, null), null, params)

            val search = changeZone(mapOf("Origin" to "Library,Graveyard"))
            val noLooking = changeZone(mapOf("Origin" to "Library", "NoLooking" to "True"))
            val handNoLooking = changeZone(mapOf("Origin" to "Hand", "NoLooking" to "True"))
            assertSoftly {
                SpellAbilityShapes.isLibrarySearch(search) shouldBe true
                SpellAbilityShapes.isLibraryChoiceWithoutSearch(search) shouldBe false
                SpellAbilityShapes.isLibrarySearch(noLooking) shouldBe false
                SpellAbilityShapes.isLibraryChoiceWithoutSearch(noLooking) shouldBe true
                SpellAbilityShapes.isLibrarySearch(handNoLooking) shouldBe false
                SpellAbilityShapes.isLibraryChoiceWithoutSearch(handNoLooking) shouldBe false
                SpellAbilityShapes.isLibrarySearch(changeZone(mapOf("Origin" to "Hand"))) shouldBe false
                SpellAbilityShapes.isLibrarySearch(null) shouldBe false
            }
        }
    })

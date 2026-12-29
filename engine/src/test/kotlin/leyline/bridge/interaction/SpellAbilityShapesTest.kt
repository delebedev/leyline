package leyline.bridge.interaction

import forge.StaticData
import forge.game.ability.AbilityFactory
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.spellability.AbilitySub
import forge.game.spellability.AlternativeCost
import forge.game.spellability.SpellAbility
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

        test("library zone changes split into searches and choices among identified cards without searching") {
            fun changeZone(params: Map<String, String>) = AbilitySub(ApiType.ChangeZone, Card(7, null), null, params)

            val identified = mapOf("NoLooking" to "True", "ChangeType" to "Land.Basic+IsRemembered")
            val noLooking = changeZone(identified + ("Origin" to "Library"))
            val alternative = changeZone(identified + ("OriginAlternative" to "Library"))
            val mixedOrigin = changeZone(identified + ("Origin" to "Library,Graveyard"))
            val alternativeGraveyard = changeZone(identified + mapOf("Origin" to "Library", "OriginAlternative" to "Graveyard"))
            val noOrigin = changeZone(identified)
            val unidentified = changeZone(mapOf("Origin" to "Library", "NoLooking" to "True", "ChangeType" to "Plains.YouCtrl"))
            val definedChosen = changeZone(mapOf("Origin" to "Library", "NoLooking" to "True", "Defined" to "ChosenCard"))
            val handNoLooking = changeZone(identified + ("Origin" to "Hand"))
            assertSoftly {
                SpellAbilityShapes.isLibraryChoiceWithoutSearch(noLooking) shouldBe true
                SpellAbilityShapes.isLibrarySearch(noLooking) shouldBe false
                SpellAbilityShapes.isLibraryChoiceWithoutSearch(alternative) shouldBe true
                SpellAbilityShapes.isLibraryChoiceWithoutSearch(definedChosen) shouldBe true
                // A choice that may also take cards from another zone keeps the search rule.
                SpellAbilityShapes.isLibraryChoiceWithoutSearch(mixedOrigin) shouldBe false
                SpellAbilityShapes.isLibrarySearch(mixedOrigin) shouldBe true
                SpellAbilityShapes.isLibraryChoiceWithoutSearch(alternativeGraveyard) shouldBe false
                SpellAbilityShapes.isLibraryChoiceWithoutSearch(
                    changeZone(
                        identified + ("Origin" to "Library") + ("ChangeType" to "Land.IsRemembered,Plains"),
                    ),
                ) shouldBe
                    false
                // Forge has no default origin: an absent or non-library Origin keeps the search rule.
                SpellAbilityShapes.isLibraryChoiceWithoutSearch(noOrigin) shouldBe false
                SpellAbilityShapes.isLibrarySearch(noOrigin) shouldBe true
                SpellAbilityShapes.isLibraryChoiceWithoutSearch(handNoLooking) shouldBe false
                SpellAbilityShapes.isLibrarySearch(handNoLooking) shouldBe true
                SpellAbilityShapes.isLibraryChoiceWithoutSearch(unidentified) shouldBe false
                SpellAbilityShapes.isLibrarySearch(unidentified) shouldBe true
                SpellAbilityShapes.isLibrarySearch(changeZone(mapOf("OriginAlternative" to "Library"))) shouldBe true
                SpellAbilityShapes.isLibrarySearch(changeZone(mapOf("Origin" to "Library,Graveyard"))) shouldBe true
                SpellAbilityShapes.isLibrarySearch(null) shouldBe false
            }
        }

        test("one search across a player's graveyard, hand and library is a multi-zone library search") {
            fun changeZone(origin: String) = AbilitySub(ApiType.ChangeZone, Card(7, null), null, mapOf("Origin" to origin))

            assertSoftly {
                SpellAbilityShapes.isMultiZoneLibrarySearch(changeZone("Graveyard,Hand,Library")) shouldBe true
                SpellAbilityShapes.isMultiZoneLibrarySearch(changeZone("Library,Graveyard")) shouldBe true
                // Split steps search one zone each.
                SpellAbilityShapes.isMultiZoneLibrarySearch(changeZone("Library")) shouldBe false
                SpellAbilityShapes.isMultiZoneLibrarySearch(changeZone("Hand")) shouldBe false
                SpellAbilityShapes.isMultiZoneLibrarySearch(changeZone("Graveyard,Hand")) shouldBe false
                SpellAbilityShapes.isMultiZoneLibrarySearch(changeZone("Library,Battlefield")) shouldBe false
                SpellAbilityShapes.isMultiZoneLibrarySearch(null) shouldBe false
            }
        }

        test("ChooseFromDefined over an identified set still needs a reveal to route as a pick") {
            fun subAbility(
                cardName: String,
                svar: String,
            ): SpellAbility {
                val rules = StaticData.instance().commonCards.getRules(cardName, false)
                val script =
                    rules.mainPart.variables
                        .single { it.key == svar }
                        .value
                return AbilityFactory.getAbility(script, Card(7, null))
            }

            val sanar = subAbility("Sanar, Innovative First-Year", "DBExileW")
            val portal = subAbility("Phyrexian Portal", "DBHand")
            val toymaker = subAbility("The Celestial Toymaker", "ExileDown")
            val unseenTopThird =
                AbilitySub(
                    ApiType.ChangeZone,
                    Card(7, null),
                    null,
                    mapOf("Origin" to "Library", "ChooseFromDefined" to "TopThirdOfLibrary"),
                )
            assertSoftly {
                sanar.getParam("ChooseFromDefined") shouldBe "Remembered.White"
                for (defined in listOf(sanar, portal, toymaker)) {
                    SpellAbilityShapes.isDefinedLibraryPick(defined) shouldBe true
                    SpellAbilityShapes.isLibrarySearch(defined) shouldBe true
                }
                SpellAbilityShapes.isDefinedLibraryPick(unseenTopThird) shouldBe false
                SpellAbilityShapes.isLibrarySearch(unseenTopThird) shouldBe true
            }
        }

        test("only the chooser's own one-card split of revealed lands is a library split") {
            fun firstStep(cardName: String): SpellAbility? {
                val rules = StaticData.instance().commonCards.getRules(cardName, false)
                val host = Card(7, null)
                rules.mainPart.variables.forEach { host.setSVar(it.key, it.value) }
                val script =
                    rules.mainPart.variables
                        .single { it.key == "DBChangeZone1" }
                        .value
                return AbilityFactory.getAbility(script, host)
            }

            assertSoftly {
                SpellAbilityShapes.isLibrarySplitToHand(firstStep("Cultivate")) shouldBe true
                SpellAbilityShapes.isLibrarySplitToHand(firstStep("Kodama's Reach")) shouldBe true
                SpellAbilityShapes.isLibrarySplitToHand(firstStep("Elemental Teachings")) shouldBe false
                SpellAbilityShapes.isLibrarySplitToHand(firstStep("Viewpoint Synchronization")) shouldBe false
            }
        }
    })

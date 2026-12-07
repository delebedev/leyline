package leyline.bridge

import forge.card.MagicColor
import forge.game.ability.ApiType
import forge.game.cost.Cost
import forge.game.mana.Mana
import forge.game.zone.ZoneType
import io.kotest.matchers.shouldBe
import leyline.testkit.BoardTest

class ManaAffordabilityBoundBoardTest :
    BoardTest({
        test("a paid filter's gross output counts toward colour needs") {
            val board =
                startWithBoard { _, player, _ ->
                    addCard("Swans of Bryn Argoll", player, ZoneType.Hand)
                    addCard("Azorius Signet", player, ZoneType.Battlefield)
                    repeat(3) { addCard("Wastes", player, ZoneType.Battlefield) }
                }
            val spell =
                board.human.hand
                    .card("Swans of Bryn Argoll")
                    .firstSpellAbility
            spell.activatingPlayer = board.human
            ManaAffordabilityBound.allows(spell, board.human) shouldBe true
        }

        test("hybrid Phyrexian mana stays payable with life alone") {
            val board =
                startWithBoard { _, player, _ ->
                    addCard("Standing Troops", player, ZoneType.Hand)
                }
            val spell =
                board.human.hand
                    .card("Standing Troops")
                    .firstSpellAbility
            spell.activatingPlayer = board.human
            spell.payCosts = Cost("G/W/P", false)
            // Automatic payment spends 2 life on any Phyrexian symbol it has no mana for.
            ActionManaCosts.canPayManaCost(spell, board.human) shouldBe true
            ManaAffordabilityBound.allows(spell, board.human) shouldBe true
        }

        for ((chosen, allowed) in listOf("blue" to true, "red" to false)) {
            test("a chosen-colour restriction counts Islands when $chosen is chosen: $allowed") {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard("Throne of Eldraine", player, ZoneType.Battlefield)
                        repeat(3) { addCard("Island", player, ZoneType.Battlefield) }
                    }
                val throne = board.human.battlefield.card("Throne of Eldraine")
                throne.setChosenColors(listOf(chosen))
                val draw = throne.spellAbilities.single { it.api == ApiType.Draw }
                draw.activatingPlayer = board.human
                ManaAffordabilityBound.allows(draw, board.human) shouldBe allowed
            }
        }

        for (case in listOf(
            SnowCase("Snow-Covered Forest", floating = false, allowed = true),
            SnowCase("Snow-Covered Forest", floating = true, allowed = true),
            SnowCase("Forest", floating = false, allowed = false),
        )) {
            test("a snow cost with two ${case.land}s${if (case.floating) " as floating mana" else ""} passes the bound: ${case.allowed}") {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard("Icehide Troll", player, ZoneType.Battlefield)
                        repeat(2) {
                            val source = addCard(case.land, player, ZoneType.Battlefield)
                            if (case.floating) {
                                source.setTapped(true)
                                player.manaPool.addMana(Mana(MagicColor.GREEN, source, null, player))
                            }
                        }
                    }
                val ability =
                    board.human.battlefield
                        .card("Icehide Troll")
                        .spellAbilities
                        .single { it.api == ApiType.Pump }
                ability.activatingPlayer = board.human
                ManaAffordabilityBound.allows(ability, board.human) shouldBe case.allowed
            }
        }

        for ((islands, allowed) in listOf(4 to false, 5 to true)) {
            test("a suspend whose X can't be 0 with $islands Islands passes the bound: $allowed") {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard("Aeon Chronicler", player, ZoneType.Hand)
                        repeat(islands) { addCard("Island", player, ZoneType.Battlefield) }
                    }
                val suspend =
                    board.human.hand
                        .card("Aeon Chronicler")
                        .spellAbilities
                        .single { !it.isSpell }
                suspend.activatingPlayer = board.human
                ManaAffordabilityBound.allows(suspend, board.human) shouldBe allowed
            }
        }

        for ((land, allowed) in listOf("Forest" to true, "Temple Garden" to false)) {
            test("floating mana from $land counts under a basic-lands-only restriction: $allowed") {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard("Imperiosaur", player, ZoneType.Hand)
                        repeat(4) {
                            val source = addCard(land, player, ZoneType.Battlefield)
                            source.setTapped(true)
                            player.manaPool.addMana(Mana(MagicColor.GREEN, source, null, player))
                        }
                    }
                board.game.action.checkStaticAbilities()
                val spell =
                    board.human.hand
                        .card("Imperiosaur")
                        .firstSpellAbility
                spell.activatingPlayer = board.human
                ManaAffordabilityBound.allows(spell, board.human) shouldBe allowed
            }
        }

        test("mana of a chosen colour does not pay {C}") {
            val board =
                startWithBoard { _, player, _ ->
                    addCard("Thought-Knot Seer", player, ZoneType.Hand)
                    addCard("Coldsteel Heart", player, ZoneType.Battlefield)
                    repeat(3) { addCard("Forest", player, ZoneType.Battlefield) }
                }
            board.human.battlefield
                .card("Coldsteel Heart")
                .setChosenColors(listOf("green"))
            val spell =
                board.human.hand
                    .card("Thought-Knot Seer")
                    .firstSpellAbility
            spell.activatingPlayer = board.human
            ManaAffordabilityBound.allows(spell, board.human) shouldBe false
        }

        for (
        case in
        listOf(
            BoundCase("Growth Spiral", listOf("Overflowing Basin"), false),
            BoundCase("Growth Spiral", listOf("Overflowing Basin", "Overflowing Basin"), false),
            BoundCase("Growth Spiral", listOf("Overflowing Basin", "Island"), true),
            BoundCase("Growth Spiral", listOf("Overflowing Basin", "Overflowing Basin", "Island"), true),
            BoundCase("Dark Ritual", listOf("Fetid Heath"), false),
            BoundCase("Gifted Aetherborn", listOf("Fetid Heath", "Swamp"), true),
            BoundCase("Necropotence", listOf("Fetid Heath", "Swamp"), false),
            BoundCase("Grizzly Bears", listOf("Fetid Heath", "Forest"), true),
            BoundCase("Duress", listOf("K'rrik, Son of Yawgmoth"), true),
            BoundCase("Vampire Nighthawk", listOf("K'rrik, Son of Yawgmoth"), false),
            BoundCase("Vampire Nighthawk", listOf("K'rrik, Son of Yawgmoth", "Swamp"), true),
            BoundCase("Sign in Blood", listOf("K'rrik, Son of Yawgmoth"), false, life = 3),
            BoundCase("Sign in Blood", listOf("K'rrik, Son of Yawgmoth"), true, life = 4),
            // A static spending restriction: only mana from basic lands.
            BoundCase("Imperiosaur", List(4) { "Forest" }, true),
            BoundCase("Imperiosaur", List(4) { "Temple Garden" }, false),
            // Gilded Lotus makes three mana of one colour and pays only the symbols that colour pays: not both {W} and {U}.
            BoundCase("Aang, Swift Savior", listOf("Gilded Lotus"), false),
            BoundCase("Aang, Swift Savior", listOf("Gilded Lotus", "Island"), true),
            BoundCase("Lurrus of the Dream-Den", listOf("Gilded Lotus"), true),
            // One chosen colour pays every symbol it can: white for {W} and {W/B}, black for {B}.
            BoundCase("Shadewing Laureate", listOf("Gilded Lotus", "Gilded Lotus"), true),
            BoundCase("Essenceknit Scholar", listOf("Gilded Lotus", "Forest"), true),
            // X can't be 0: X = 1 is counted before Goblin Electromancer's reduction takes it off.
            BoundCase("Mind Grind", listOf("Goblin Electromancer", "Island", "Swamp"), true),
            // Gilded Lotus taps once: three mana or one Improvise payment, not both.
            BoundCase("Arc Reactor", listOf("Gilded Lotus", "Memnite"), false),
            BoundCase("Arc Reactor", listOf("Gilded Lotus", "Memnite", "Ornithopter"), true),
            // A Spirit Guide cannot exile itself from hand to pay for its own cast.
            BoundCase("Elvish Spirit Guide", List(3) { "Plains" }, false),
            BoundCase("Elvish Spirit Guide", listOf("Plains", "Plains", "Forest"), true),
            // Mana of any colour is never colourless: {C} needs a colourless source.
            BoundCase("Thought-Knot Seer", listOf("Gilded Lotus", "Forest"), false),
            BoundCase("Thought-Knot Seer", listOf("Gilded Lotus", "Wastes"), true),
            // A Signet makes one white and one black: it pays one {B}, not two.
            BoundCase("Necropotence", listOf("Orzhov Signet", "Swamp", "Plains"), false),
            BoundCase("Necropotence", listOf("Orzhov Signet", "Swamp", "Swamp", "Plains"), true),
            BoundCase("Vindicate", listOf("Orzhov Signet", "Wastes", "Wastes"), true),
            // A land with a tap ability for each colour pays either one.
            BoundCase("Duress", listOf("Godless Shrine"), true),
            // A creature that taps for white still pays {G} by Convoke.
            BoundCase("Selfless Safewright", listOf("Avacyn's Pilgrim", "Avacyn's Pilgrim", "Plains", "Plains", "Plains"), true),
            // A life-payable symbol that life cannot cover still needs its own colour.
            BoundCase("Gitaxian Probe", listOf("Forest"), false, life = 1),
            BoundCase("Gitaxian Probe", listOf("Island"), true, life = 1),
            BoundCase("Sign in Blood", listOf("K'rrik, Son of Yawgmoth", "Forest"), false, life = 3),
            BoundCase("Sign in Blood", listOf("K'rrik, Son of Yawgmoth", "Swamp"), true, life = 3),
        )
        ) {
            test("${case.spell} with ${case.battlefield.joinToString()} at ${case.life} life passes the bound: ${case.allowed}") {
                val board =
                    startWithBoard { _, player, _ ->
                        player.setLife(case.life, null)
                        addCard(case.spell, player, ZoneType.Hand)
                        case.battlefield.forEach { addCard(it, player, ZoneType.Battlefield) }
                    }
                board.game.action.checkStaticAbilities()
                val spell =
                    board.human.hand
                        .card(case.spell)
                        .firstSpellAbility
                spell.activatingPlayer = board.human
                ManaAffordabilityBound.allows(spell, board.human) shouldBe case.allowed
                ActionAvailability.canExecute(spell, board.human) shouldBe case.allowed
            }
        }
    })

private data class BoundCase(
    val spell: String,
    val battlefield: List<String>,
    val allowed: Boolean,
    val life: Int = 20,
)

private data class SnowCase(
    val land: String,
    val floating: Boolean,
    val allowed: Boolean,
)

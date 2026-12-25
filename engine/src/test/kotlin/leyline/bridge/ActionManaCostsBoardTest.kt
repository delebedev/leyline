package leyline.bridge

import forge.game.card.CounterEnumType
import forge.game.cost.Cost
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import leyline.testkit.BoardTest

class ActionManaCostsBoardTest :
    BoardTest({
        for ((life, payable) in listOf(20 to true, 5 to false)) {
            test("Phyrexian life payment with four mana and $life life is $payable") {
                val board =
                    startWithBoard { _, player, _ ->
                        player.setLife(life, null)
                        addCard("K'rrik, Son of Yawgmoth", player, ZoneType.Hand)
                        repeat(4) { addCard("Swamp", player, ZoneType.Battlefield) }
                    }
                val spell =
                    board.human.hand
                        .card("K'rrik, Son of Yawgmoth")
                        .firstSpellAbility
                spell.activatingPlayer = board.human
                assertSoftly {
                    ActionManaCosts.canPayManaCost(spell, board.human) shouldBe payable
                    board.human.life shouldBe life
                }
            }
        }

        for ((helpers, payable) in listOf(2 to false, 3 to true)) {
            test("a waterbend {3} ability that taps its source is payable with $helpers other creatures: $payable") {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard("North Pole Patrol", player, ZoneType.Battlefield).setSickness(false)
                        repeat(helpers) { addCard("Memnite", player, ZoneType.Battlefield) }
                    }
                val waterbend =
                    board.human
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .first { it.name == "North Pole Patrol" }
                        .spellAbilities
                        .first { it.payCosts?.maxWaterbend != null }
                waterbend.activatingPlayer = board.human
                ActionManaCosts.canPayManaCost(waterbend, board.human) shouldBe payable
            }
        }

        // Bestow makes the card an Aura, which only a copy of it in that form shows to Transcendent Envoy.
        for (grant in listOf("Thrumming Stone", "Maelstrom Nexus")) {
            test("bestow keeps its Aura cost reduction while $grant grants a keyword to spells") {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard("Hopeful Eidolon", player, ZoneType.Hand)
                        addCard("Transcendent Envoy", player, ZoneType.Battlefield)
                        addCard(grant, player, ZoneType.Battlefield)
                        repeat(3) { addCard("Plains", player, ZoneType.Battlefield) }
                    }
                val eidolon = board.human.hand.card("Hopeful Eidolon")
                val bestow = eidolon.getAllPossibleAbilities(board.human, false).first { it.isBestow }
                assertSoftly {
                    ActionManaCosts.canPayManaCost(bestow, board.human) shouldBe true
                    ActionManaCosts.canPayManaCost(eidolon.firstSpellAbility, board.human) shouldBe true
                }
            }
        }

        test("mixed Phyrexian colors can spend life on the color without a source") {
            val board =
                startWithBoard { _, player, _ ->
                    player.setLife(2, null)
                    addCard("Standing Troops", player, ZoneType.Hand)
                    addCard("Swamp", player, ZoneType.Battlefield)
                }
            val spell =
                board.human.hand
                    .card("Standing Troops")
                    .firstSpellAbility
            spell.activatingPlayer = board.human
            spell.payCosts = Cost("B/P R/P", false)
            ActionManaCosts.canPayManaCost(spell, board.human) shouldBe true
            board.human.life shouldBe 2
        }

        test("mixed Phyrexian colors share one life budget") {
            val board =
                startWithBoard { _, player, _ ->
                    player.setLife(3, null)
                    addCard("Standing Troops", player, ZoneType.Hand)
                }
            val spell =
                board.human.hand
                    .card("Standing Troops")
                    .firstSpellAbility
            spell.activatingPlayer = board.human
            spell.payCosts = Cost("B/P R/P", false)
            ActionManaCosts.canPayManaCost(spell, board.human) shouldBe false
            board.human.life shouldBe 3
        }

        test("Phyrexian life payment preserves the complete generic cost") {
            val board =
                startWithBoard { _, player, _ ->
                    addCard("Standing Troops", player, ZoneType.Hand)
                    repeat(5) { addCard("Swamp", player, ZoneType.Battlefield) }
                }
            val spell =
                board.human.hand
                    .card("Standing Troops")
                    .firstSpellAbility
            spell.activatingPlayer = board.human
            spell.payCosts = Cost("6 B/P B/P B/P", false)
            ActionManaCosts.canPayManaCost(spell, board.human) shouldBe false
        }

        for ((cardName, lands) in listOf(
            "Spiteful Visions" to listOf("Swamp", "Island", "Island", "Island"),
            "Creakwood Liege" to listOf("Swamp", "Forest", "Island", "Island"),
            "Growing Ranks" to listOf("Forest", "Island", "Island", "Island"),
        )) {
            test("$cardName requires every ordinary hybrid pip") {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard(cardName, player, ZoneType.Hand)
                        lands.forEach { addCard(it, player, ZoneType.Battlefield) }
                    }
                val spell =
                    board.human.hand
                        .card(cardName)
                        .firstSpellAbility
                spell.activatingPlayer = board.human

                ActionManaCosts.canPayManaCost(spell, board.human) shouldBe false
                ActionAvailability.canExecute(spell, board.human) shouldBe false
            }
        }

        for ((cardName, lands) in listOf(
            "Spiteful Visions" to listOf("Swamp", "Mountain", "Island", "Island"),
            "Creakwood Liege" to listOf("Swamp", "Forest", "Forest", "Island"),
            "Growing Ranks" to listOf("Forest", "Plains", "Island", "Island"),
        )) {
            test("$cardName accepts mixed ordinary hybrid payment") {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard(cardName, player, ZoneType.Hand)
                        lands.forEach { addCard(it, player, ZoneType.Battlefield) }
                    }
                val spell =
                    board.human.hand
                        .card(cardName)
                        .firstSpellAbility
                spell.activatingPlayer = board.human

                ActionManaCosts.canPayManaCost(spell, board.human) shouldBe true
            }
        }

        test("Gilded Lotus pays a hybrid symbol on a board leaning to another colour") {
            val board =
                startWithBoard { _, player, _ ->
                    addCard("Boros Recruit", player, ZoneType.Hand)
                    addCard("Llanowar Elves", player, ZoneType.Hand)
                    addCard("Gilded Lotus", player, ZoneType.Battlefield)
                    repeat(2) { addCard("Grizzly Bears", player, ZoneType.Battlefield) }
                }
            val spell =
                board.human.hand
                    .card("Boros Recruit")
                    .firstSpellAbility

            ActionAvailability.affordability(spell, board.human) shouldBe Affordability.Affordable
        }

        test("convoke with Gilded Lotus and a creature is affordable") {
            val board =
                startWithBoard { _, player, _ ->
                    addCard("Appeal to Eirdu", player, ZoneType.Hand)
                    addCard("Gilded Lotus", player, ZoneType.Battlefield)
                    addCard("Grizzly Bears", player, ZoneType.Battlefield)
                }
            val spell =
                board.human.hand
                    .card("Appeal to Eirdu")
                    .firstSpellAbility

            ActionAvailability.affordability(spell, board.human) shouldBe Affordability.Affordable
        }

        for ((creature, payable) in listOf("Savannah Lions" to true, "Grizzly Bears" to false)) {
            test("convoke pays the white symbol of Conclave Tribunal with $creature: $payable") {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard("Conclave Tribunal", player, ZoneType.Hand)
                        repeat(3) { addCard("Forest", player, ZoneType.Battlefield) }
                        addCard(creature, player, ZoneType.Battlefield)
                    }
                val spell =
                    board.human.hand
                        .card("Conclave Tribunal")
                        .firstSpellAbility
                spell.activatingPlayer = board.human

                ActionAvailability.canPayMana(spell, board.human) shouldBe payable
            }
        }

        for ((islands, payable) in listOf(2 to true, 1 to false)) {
            test("improvise pays Reverse Engineer with $islands Islands and four artifacts: $payable") {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard("Reverse Engineer", player, ZoneType.Hand)
                        repeat(islands) { addCard("Island", player, ZoneType.Battlefield) }
                        repeat(4) { addCard("Ornithopter", player, ZoneType.Battlefield) }
                    }
                val spell =
                    board.human.hand
                        .card("Reverse Engineer")
                        .firstSpellAbility
                spell.activatingPlayer = board.human

                ActionAvailability.canPayMana(spell, board.human) shouldBe payable
            }
        }

        test("Myr Reservoir, whose mana Reverse Engineer can't spend, pays its improvise") {
            val board =
                startWithBoard { _, player, _ ->
                    addCard("Reverse Engineer", player, ZoneType.Hand)
                    repeat(2) { addCard("Island", player, ZoneType.Battlefield) }
                    addCard("Myr Reservoir", player, ZoneType.Battlefield)
                    repeat(2) { addCard("Ornithopter", player, ZoneType.Battlefield) }
                }
            val spell =
                board.human.hand
                    .card("Reverse Engineer")
                    .firstSpellAbility
            spell.activatingPlayer = board.human

            ActionAvailability.canPayMana(spell, board.human) shouldBe true
        }

        for ((ornithopters, payable) in listOf(2 to true, 1 to false)) {
            // the Islands pay {U}{U}, so nothing pays the Signet's {1}: it pays only by Improvise
            test("Boros Signet, with no mana for its {1}, improvises with $ornithopters Ornithopters for Reverse Engineer: $payable") {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard("Reverse Engineer", player, ZoneType.Hand)
                        repeat(2) { addCard("Island", player, ZoneType.Battlefield) }
                        addCard("Boros Signet", player, ZoneType.Battlefield)
                        repeat(ornithopters) { addCard("Ornithopter", player, ZoneType.Battlefield) }
                    }
                val spell =
                    board.human.hand
                        .card("Reverse Engineer")
                        .firstSpellAbility
                spell.activatingPlayer = board.human

                ActionAvailability.canPayMana(spell, board.human) shouldBe payable
            }
        }

        for ((ornithopters, expected) in listOf(2 to Affordability.Affordable, 1 to Affordability.Unaffordable)) {
            test("Victory Chimes, whose mana comes from a sub-ability, with $ornithopters Ornithopters: $expected for Reverse Engineer") {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard("Reverse Engineer", player, ZoneType.Hand)
                        repeat(2) { addCard("Island", player, ZoneType.Battlefield) }
                        addCard("Victory Chimes", player, ZoneType.Battlefield)
                        repeat(ornithopters) { addCard("Ornithopter", player, ZoneType.Battlefield) }
                    }
                val spell =
                    board.human.hand
                        .card("Reverse Engineer")
                        .firstSpellAbility
                spell.activatingPlayer = board.human

                ActionAvailability.affordability(spell, board.human) shouldBe expected
            }
        }

        test("Llanowar Elves convokes for Hogaak, whose cast can't spend its mana") {
            val board =
                startWithBoard { _, player, _ ->
                    addCard("Hogaak, Arisen Necropolis", player, ZoneType.Hand)
                    repeat(6) { addCard("Walking Corpse", player, ZoneType.Battlefield) }
                    addCard("Llanowar Elves", player, ZoneType.Battlefield)
                }
            val spell =
                board.human.hand
                    .card("Hogaak, Arisen Necropolis")
                    .firstSpellAbility
            spell.activatingPlayer = board.human

            ActionAvailability.canPayMana(spell, board.human) shouldBe true
        }

        for ((corpses, payable) in listOf(7 to true, 6 to false)) {
            test("Convoke pays Hogaak's hybrid symbols with $corpses black creatures: $payable") {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard("Hogaak, Arisen Necropolis", player, ZoneType.Hand)
                        repeat(corpses) { addCard("Walking Corpse", player, ZoneType.Battlefield) }
                    }
                val spell =
                    board.human.hand
                        .card("Hogaak, Arisen Necropolis")
                        .firstSpellAbility
                spell.activatingPlayer = board.human

                ActionAvailability.canPayMana(spell, board.human) shouldBe payable
            }
        }

        test("Become Immense is offered when Delve pays the rest of its cost") {
            val board =
                startWithBoard { _, player, _ ->
                    addCard("Become Immense", player, ZoneType.Hand)
                    addCard("Grizzly Bears", player, ZoneType.Battlefield)
                    repeat(2) { addCard("Plains", player, ZoneType.Graveyard) }
                    repeat(4) { addCard("Forest", player, ZoneType.Battlefield) }
                }
            val spell =
                board.human.hand
                    .card("Become Immense")
                    .firstSpellAbility

            ActionAvailability.affordability(spell, board.human) shouldBe Affordability.Affordable
        }

        test("Adipose Offspring's emerge is offered when the sacrifice pays the rest of its cost") {
            val board =
                startWithBoard { _, player, _ ->
                    addCard("Adipose Offspring", player, ZoneType.Hand)
                    addCard("Hill Giant", player, ZoneType.Battlefield)
                    repeat(2) { addCard("Plains", player, ZoneType.Battlefield) }
                }
            val emerge =
                board.human.hand
                    .card("Adipose Offspring")
                    .spellAbilities
                    .first { it.isEmerge }

            ActionAvailability.affordability(emerge, board.human) shouldBe Affordability.Affordable
        }

        for ((artifacts, payable) in listOf(listOf("Gilded Lotus", "Millstone") to true, listOf("Gilded Lotus") to false)) {
            test(
                "Crabomination's emerge sacrifices another artifact when the Lotus pays {B}{B}, with ${artifacts.joinToString()}: $payable",
            ) {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard("Crabomination", player, ZoneType.Hand)
                        artifacts.forEach { addCard(it, player, ZoneType.Battlefield) }
                        repeat(2) { addCard("Mountain", player, ZoneType.Battlefield) }
                    }
                val emerge =
                    board.human.hand
                        .card("Crabomination")
                        .spellAbilities
                        .first { it.isEmerge }

                ActionAvailability.affordability(emerge, board.human).offered shouldBe payable
            }
        }

        for ((artifacts, payable) in listOf(listOf("Memnite") to false, listOf("Memnite", "Ornithopter") to true)) {
            test("Gilded Lotus pays Arc Reactor's improvise or its mana, not both, with ${artifacts.joinToString()}: $payable") {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard("Arc Reactor", player, ZoneType.Hand)
                        addCard("Gilded Lotus", player, ZoneType.Battlefield)
                        artifacts.forEach { addCard(it, player, ZoneType.Battlefield) }
                    }
                val spell =
                    board.human.hand
                        .card("Arc Reactor")
                        .firstSpellAbility
                spell.activatingPlayer = board.human

                ActionAvailability.canPayMana(spell, board.human) shouldBe payable
            }
        }

        for ((mountains, payable) in listOf(6 to true, 5 to false)) {
            test("Spectral Procession with $mountains Mountains pays each {2/W} with two generic: $payable") {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard("Spectral Procession", player, ZoneType.Hand)
                        repeat(mountains) { addCard("Mountain", player, ZoneType.Battlefield) }
                    }
                val spell =
                    board.human.hand
                        .card("Spectral Procession")
                        .firstSpellAbility
                spell.activatingPlayer = board.human

                ActionManaCosts.canPayManaCost(spell, board.human) shouldBe payable
            }
        }

        test("a two-generic hybrid cost still needs its ordinary hybrid symbol") {
            val board =
                startWithBoard { _, player, _ ->
                    addCard("Standing Troops", player, ZoneType.Hand)
                    repeat(2) { addCard("Island", player, ZoneType.Battlefield) }
                }
            val spell =
                board.human.hand
                    .card("Standing Troops")
                    .firstSpellAbility
            spell.activatingPlayer = board.human
            spell.payCosts = Cost("2B BR", false)

            ActionManaCosts.canPayManaCost(spell, board.human) shouldBe false
        }

        test("equip affordability considers the enchanted target without committing it") {
            val board = startPuzzleAtMain1FromResource("data/puzzles/strong-back-equip.pzl")
            val player = board.human
            val collar = player.battlefield.card("Basilisk Collar")
            val equip = getNonManaActivatedAbilities(collar, player).single { it.isEquip }
            equip.activatingPlayer = player
            val targets = equip.targets

            assertSoftly {
                ActionManaCosts.canPayManaCost(equip, player) shouldBe true
                equip.targets shouldBeSameInstanceAs targets
                equip.targets.size shouldBe 0
                ActionManaCosts.computeEffectiveCost(equip, player)?.genericCost shouldBe 2
            }
        }

        test("selected equip target determines the exact payable cost") {
            val board = startPuzzleAtMain1FromResource("data/puzzles/strong-back-equip.pzl")
            val player = board.human
            val collar = player.battlefield.card("Basilisk Collar")
            val equip = getNonManaActivatedAbilities(collar, player).single { it.isEquip }
            equip.activatingPlayer = player
            equip.targets.add(player.battlefield.card("Grizzly Bears"))
            val targets = equip.targets

            assertSoftly {
                ActionManaCosts.computeEffectiveCost(equip, player)?.genericCost shouldBe 0
                ActionManaCosts.canPayManaCost(equip, player) shouldBe true
                equip.targets shouldBeSameInstanceAs targets
                equip.targets.size shouldBe 1
            }
        }

        test("an unenchanted equip target remains unaffordable without mana") {
            val board =
                startWithBoard { _, player, _ ->
                    addCard("Grizzly Bears", player, ZoneType.Battlefield)
                    addCard("Basilisk Collar", player, ZoneType.Battlefield)
                }
            val player = board.human
            val collar = player.battlefield.card("Basilisk Collar")
            val equip = getNonManaActivatedAbilities(collar, player).single { it.isEquip }
            equip.activatingPlayer = player
            ActionManaCosts.canPayManaCost(equip, player) shouldBe false
            equip.targets.add(player.battlefield.card("Grizzly Bears"))
            ActionManaCosts.computeEffectiveCost(equip, player)?.genericCost shouldBe 2
            ActionManaCosts.canPayManaCost(equip, player) shouldBe false
        }

        test("an illegal enchanted target cannot make equip affordable") {
            val board = startPuzzleAtMain1FromResource("data/puzzles/strong-back-equip.pzl")
            val player = board.human
            player.battlefield.card("Grizzly Bears").addIntrinsicKeyword("Shroud")
            val equip = getNonManaActivatedAbilities(player.battlefield.card("Basilisk Collar"), player).single { it.isEquip }
            equip.activatingPlayer = player
            val targets = equip.targets

            assertSoftly {
                ActionManaCosts.canPayManaCost(equip, player) shouldBe false
                equip.targets shouldBeSameInstanceAs targets
                equip.targets.size shouldBe 0
            }
        }

        test("a selected unenchanted target cannot borrow another target's reduction") {
            val board = startPuzzleAtMain1FromResource("data/puzzles/strong-back-equip-unpaid.pzl")
            val player = board.human
            val equip = getNonManaActivatedAbilities(player.battlefield.card("Basilisk Collar"), player).single { it.isEquip }
            equip.activatingPlayer = player
            equip.targets.add(player.battlefield.card("Centaur Courser"))
            val targets = equip.targets

            assertSoftly {
                ActionManaCosts.canPayManaCost(equip, player) shouldBe false
                equip.targets shouldBeSameInstanceAs targets
                equip.targets.targetCards.single() shouldBe player.battlefield.card("Centaur Courser")
            }
        }

        test("a Swamp funds Graven Cairns for Hypnotic Specter's second black") {
            val board =
                startWithBoard { _, player, _ ->
                    addCard("Hypnotic Specter", player, ZoneType.Hand)
                    listOf("Swamp", "Graven Cairns", "Wastes").forEach { addCard(it, player, ZoneType.Battlefield) }
                }
            val spell =
                board.human.hand
                    .card("Hypnotic Specter")
                    .firstSpellAbility

            ActionAvailability.affordability(spell, board.human) shouldBe Affordability.Affordable
        }

        test("Cactus Preserve taps for one of the three mana of its own animation") {
            val board =
                startWithBoard { _, player, _ ->
                    addCard("Cactus Preserve", player, ZoneType.Battlefield)
                    repeat(2) { addCard("Forest", player, ZoneType.Battlefield) }
                }
            val animate = getNonManaActivatedAbilities(board.human.battlefield.card("Cactus Preserve"), board.human).single()

            ActionAvailability.affordability(animate, board.human) shouldBe Affordability.Affordable
        }

        test("Astrolabe funded by a Forest pays for a spell with an empty library") {
            val board =
                startWithBoard { _, player, _ ->
                    addCard("Grizzly Bears", player, ZoneType.Hand)
                    addCard("Astrolabe", player, ZoneType.Battlefield)
                    addCard("Forest", player, ZoneType.Battlefield)
                }
            val spell =
                board.human.hand
                    .card("Grizzly Bears")
                    .firstSpellAbility

            ActionAvailability.affordability(spell, board.human) shouldBe Affordability.Affordable
        }

        for ((counters, offered) in listOf(0 to false, 2 to true)) {
            test("Arcee, Sharpshooter with $counters +1/+1 counters offers its counter ability: $offered") {
                val board =
                    startWithBoard { _, player, _ ->
                        addCard("Arcee, Sharpshooter", player, ZoneType.Battlefield)
                        addCard("Mountain", player, ZoneType.Battlefield)
                    }
                val arcee = board.human.battlefield.card("Arcee, Sharpshooter")
                arcee.setCounters(CounterEnumType.P1P1, counters)
                val ability = getNonManaActivatedAbilities(arcee, board.human).single { it.payCosts.hasXInAnyCostPart() }

                ActionAvailability.canExecute(ability, board.human) shouldBe offered
            }
        }
    })

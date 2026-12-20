package leyline.game.annotations

import forge.game.ability.AbilityKey
import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.game.InMemoryCardRepository
import leyline.game.annotations.AbilityWordScanner
import leyline.game.codes.DetailKeys
import leyline.game.mapping.FrameIdResolver
import leyline.game.mapping.PersistentAbilityWordFeedBuilder
import leyline.game.mapping.ProjectionCardReferences
import leyline.game.snapshot.GsmSnapshot
import leyline.game.state.PersistentFeedFacts
import leyline.game.state.ProjectionState
import leyline.game.state.PromptProjectionFacts
import leyline.testkit.BoardTest
import leyline.testkit.humanPlayer
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.CardType

class AbilityWordScannerTest :
    BoardTest({

        test("Station thresholds emit StationLevelThreshold entries after charge counters exist") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Lumen-Class Frigate", human, ZoneType.Battlefield)
                }
            val human = game.humanPlayer
            val frigate = human.battlefield.card("Lumen-Class Frigate")
            frigate.addCounterInternal(CounterEnumType.CHARGE, 3, human, true, null, AbilityKey.newMap())
            val iid = b.instanceId(frigate)

            val results =
                AbilityWordScanner
                    .scan(
                        battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                        instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                        registryResolver = { card ->
                            val grpId = b.cardRepository.findGrpIdByName(card.name) ?: 0
                            b.abilityRegistryFor(card, b.cardRepository.findByGrpId(grpId))
                        },
                    ).filter { it.abilityWordName == "StationLevelThreshold" }

            results shouldHaveSize 2
            assertSoftly {
                results.map { it.instanceId }.toSet() shouldBe setOf(iid)
                results.map { it.value }.toSet() shouldBe setOf(3)
                results.map { it.threshold }.toSet() shouldBe setOf(2, 12)
                results.map { it.abilityGrpId }.toSet() shouldBe setOf(60002, 60024)
            }
        }

        test("Threshold creature emits AbilityWordActive with GY count") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Dreadwing Scavenger", human, ZoneType.Battlefield)
                    repeat(5) { addCard("Plains", human, ZoneType.Graveyard) }
                }
            val human = game.humanPlayer
            val scavenger =
                human.battlefield.card("Dreadwing Scavenger")
            val iid = b.instanceId(scavenger)

            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { card ->
                        val grpId = b.cardRepository.findGrpIdByName(card.name) ?: 0
                        val cardData = b.cardRepository.findByGrpId(grpId)
                        b.abilityRegistryFor(card, cardData)
                    },
                )

            results shouldHaveSize 1
            val r = results[0]
            assertSoftly {
                r.instanceId shouldBe iid
                r.abilityWordName shouldBe "Threshold"
                r.value shouldBe 5
                r.threshold shouldBe 7
            }
        }

        test("Delirium and Metalcraft show one seat row per name; LifeGainedThisTurn names its card and keeps AbilityGrpId") {
            // protocol: AbilityWordActive.affector-by-name, AbilityWordActive.one-row-per-seat, AbilityWordActive.seat-no-grpid
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Inquisitor's Ox", human, ZoneType.Battlefield)
                    addCard("Inquisitor's Ox", human, ZoneType.Battlefield)
                    addCard("Razorfield Rhino", human, ZoneType.Battlefield)
                    addCard("Poisoner's Apprentice", human, ZoneType.Battlefield)
                    addCard("Plains", human, ZoneType.Graveyard)
                }
            val human = game.humanPlayer
            human.lifeGainedThisTurn = 2
            val seat = game.registeredPlayers.indexOf(human) + 1
            val oxen =
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { it.name == "Inquisitor's Ox" }
                    .map { b.instanceId(it) }
            val rhino = b.instanceId(human.battlefield.card("Razorfield Rhino"))
            val apprentice = b.instanceId(human.battlefield.card("Poisoner's Apprentice"))

            val entries =
                AbilityWordScanner.scan(
                    battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { card ->
                        val grpId = b.cardRepository.findGrpIdByName(card.name) ?: 0
                        b.abilityRegistryFor(card, b.cardRepository.findByGrpId(grpId))
                    },
                )
            val rows =
                PersistentAbilityWordFeedBuilder
                    .build(
                        events = emptyList(),
                        snap = GsmSnapshot.forTest(abilityWordEntries = entries),
                        prev = null,
                        frameIds = FrameIdResolver(ProjectionState.initial().editor().identities),
                        promptFacts = PromptProjectionFacts(),
                        facts = PersistentFeedFacts(),
                        references = ProjectionCardReferences(InMemoryCardRepository()),
                    ).groupBy { row -> row.detailsList.single { it.key == DetailKeys.ABILITY_WORD_NAME }.getValueString(0) }

            fun AnnotationInfo.hasAbilityGrpId() = detailsList.any { it.key == DetailKeys.ABILITY_GRP_ID_UPPER }

            assertSoftly {
                rows.keys shouldContainAll setOf("Delirium", "Metalcraft", "LifeGainedThisTurn")
                rows.getValue("Delirium").single().affectedIdsList shouldContainExactlyInAnyOrder oxen
                rows.getValue("Metalcraft").single().affectedIdsList shouldBe listOf(rhino)
                listOf("Delirium", "Metalcraft").map { rows.getValue(it).single().affectorId } shouldBe listOf(seat, seat)
                listOf("Delirium", "Metalcraft").map { rows.getValue(it).single().hasAbilityGrpId() } shouldBe listOf(false, false)
                rows.getValue("LifeGainedThisTurn").single().affectorId shouldBe apprentice
                rows.getValue("LifeGainedThisTurn").single().hasAbilityGrpId() shouldBe true
            }
        }

        test("Delirium row lists the graveyard's card types once each, and none at zero") {
            // protocol: AbilityWordActive.delirium-types
            fun deliriumRow(graveyard: List<String>): AnnotationInfo {
                val (b, game, _) =
                    startWithBoard { _, human, _ ->
                        addCard("Inquisitor's Ox", human, ZoneType.Battlefield)
                        graveyard.forEach { addCard(it, human, ZoneType.Graveyard) }
                    }
                val human = game.humanPlayer
                val entries =
                    AbilityWordScanner.scan(
                        battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                        instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                        registryResolver = { null },
                    )
                return PersistentAbilityWordFeedBuilder
                    .build(
                        events = emptyList(),
                        snap = GsmSnapshot.forTest(abilityWordEntries = entries),
                        prev = null,
                        frameIds = FrameIdResolver(ProjectionState.initial().editor().identities),
                        promptFacts = PromptProjectionFacts(),
                        facts = PersistentFeedFacts(),
                        references = ProjectionCardReferences(InMemoryCardRepository()),
                    ).single { row -> row.detailsList.any { it.key == DetailKeys.ABILITY_WORD_NAME && it.getValueString(0) == "Delirium" } }
            }

            fun AnnotationInfo.ints(key: String) = detailsList.firstOrNull { it.key == key }?.valueInt32List

            val counted = deliriumRow(listOf("Plains", "Grizzly Bears", "Forest", "Shock"))
            val empty = deliriumRow(emptyList())
            assertSoftly {
                counted.ints(DetailKeys.VALUE) shouldBe listOf(3)
                counted.ints(DetailKeys.TYPES).shouldNotBeNull() shouldContainExactlyInAnyOrder
                    listOf(CardType.Land_a80b, CardType.Creature, CardType.Instant).map { it.number }
                empty.ints(DetailKeys.VALUE) shouldBe listOf(0)
                empty.ints(DetailKeys.TYPES) shouldBe null
            }
        }

        test("Morbid card with dead creature emits per-player AbilityWordEntry") {
            val (b, game, _) =
                startWithBoard { _, human, ai ->
                    addCard("Cackling Prowler", human, ZoneType.Battlefield)
                    addCard("Grizzly Bears", ai, ZoneType.Battlefield)
                }
            val human = game.humanPlayer
            val prowler =
                human.battlefield.card("Cackling Prowler")
            val prowlerIid = b.instanceId(prowler)

            // Kill the AI creature to trigger morbid condition
            val ai = game.registeredPlayers.find { it != human }!!
            val bear = ai.getZone(ZoneType.Battlefield).cards.first()
            game.action.moveToGraveyard(bear, null)

            val allBf = game.registeredPlayers.flatMap { it.getZone(ZoneType.Battlefield).cards.toList() }
            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = allBf,
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { card ->
                        val grpId = b.cardRepository.findGrpIdByName(card.name) ?: 0
                        b.abilityRegistryFor(card, b.cardRepository.findByGrpId(grpId))
                    },
                )

            val morbidEntry = results.firstOrNull { it.abilityWordName == "Morbid" }
            assertSoftly {
                morbidEntry.shouldNotBeNull()
                morbidEntry.affectorId shouldBe 1 // human seatId
                morbidEntry.affectedIds shouldContain prowlerIid
                morbidEntry.value shouldBe null // boolean-only
                morbidEntry.threshold shouldBe null // boolean-only
            }
        }

        test("Morbid card with no creature death emits no entry") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Cackling Prowler", human, ZoneType.Battlefield)
                }

            val allBf = game.registeredPlayers.flatMap { it.getZone(ZoneType.Battlefield).cards.toList() }
            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = allBf,
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { _ -> null },
                )

            results.filter { it.abilityWordName == "Morbid" }.shouldBeEmpty()
        }

        test("Morbid and Threshold on same scan does not interfere") {
            val (b, game, _) =
                startWithBoard { _, human, ai ->
                    addCard("Cackling Prowler", human, ZoneType.Battlefield)
                    addCard("Dreadwing Scavenger", human, ZoneType.Battlefield)
                    repeat(5) { addCard("Plains", human, ZoneType.Graveyard) }
                    addCard("Grizzly Bears", ai, ZoneType.Battlefield)
                }
            val human = game.humanPlayer
            val ai = game.registeredPlayers.find { it != human }!!
            val bear = ai.getZone(ZoneType.Battlefield).cards.first()
            game.action.moveToGraveyard(bear, null)

            val allBf = game.registeredPlayers.flatMap { it.getZone(ZoneType.Battlefield).cards.toList() }
            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = allBf,
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { card ->
                        val grpId = b.cardRepository.findGrpIdByName(card.name) ?: 0
                        b.abilityRegistryFor(card, b.cardRepository.findByGrpId(grpId))
                    },
                )

            results.count { it.abilityWordName == "Morbid" } shouldBe 1
            results.count { it.abilityWordName == "Threshold" } shouldBe 1
        }

        test("no ability word cards returns empty") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val human = game.humanPlayer

            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { _ -> null },
                )

            results.shouldBeEmpty()
        }

        test("Raid card without attack this turn emits no AbilityWordActive") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Rigging Runner", human, ZoneType.Battlefield)
                }
            val human = game.humanPlayer
            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { _ -> null },
                )
            results.filter { it.abilityWordName == "Raid" }.shouldBeEmpty()
        }

        test("Flurry card with 0 spells cast emits value=0 threshold=2") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Jeskai Devotee", human, ZoneType.Battlefield)
                }
            val human = game.humanPlayer
            val devotee =
                human.battlefield.card("Jeskai Devotee")
            val devoteeIid = b.instanceId(devotee)

            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { _ -> null },
                )

            val flurry = results.firstOrNull { it.abilityWordName == "Flurry" }
            assertSoftly {
                flurry.shouldNotBeNull()
                flurry.value shouldBe 0
                flurry.threshold shouldBe 2
                flurry.affectorId shouldBe 1
                flurry.affectedIds shouldContain devoteeIid
            }
        }

        test("Expend permanent emits spent mana value and source ability identity below threshold") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Roughshod Duo", human, ZoneType.Battlefield)
                }
            val human = board.game.humanPlayer
            human.expentThisTurn = 3
            val duo = human.battlefield.card("Roughshod Duo")
            val duoIid = board.bridge.instanceId(duo)

            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                    instanceIdResolver = { fid -> board.bridge.getOrAllocInstanceId(fid) },
                    registryResolver = { card ->
                        val grpId = board.bridge.cardRepository.findGrpIdByName(card.name) ?: 0
                        board.bridge.abilityRegistryFor(card, board.bridge.cardRepository.findByGrpId(grpId))
                    },
                )

            val expend = results.firstOrNull { it.abilityWordName == "ExpendedMana" }
            assertSoftly {
                expend.shouldNotBeNull()
                expend.instanceId shouldBe duoIid
                expend.value shouldBe 3
                expend.threshold shouldBe 4
                expend.abilityGrpId shouldBe 174034
            }
        }

        test("Expend value reaches threshold and resets with the turn counter") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Teapot Slinger", human, ZoneType.Battlefield)
                }
            val human = board.game.humanPlayer

            fun expendValue(): AbilityWordScanner.AbilityWordEntry {
                val results =
                    AbilityWordScanner.scan(
                        battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                        instanceIdResolver = { fid -> board.bridge.getOrAllocInstanceId(fid) },
                        registryResolver = { card ->
                            val grpId = board.bridge.cardRepository.findGrpIdByName(card.name) ?: 0
                            board.bridge.abilityRegistryFor(card, board.bridge.cardRepository.findByGrpId(grpId))
                        },
                    )
                return results.first { it.abilityWordName == "ExpendedMana" }
            }

            human.expentThisTurn = 4
            assertSoftly {
                expendValue().value shouldBe 4
                expendValue().threshold shouldBe 4
                expendValue().abilityGrpId shouldBe 174043
            }

            human.expentThisTurn = 0
            expendValue().value shouldBe 0
        }

        test("Flurry card with 2 spells cast this turn emits value=2") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Jeskai Devotee", human, ZoneType.Battlefield)
                }
            val human = game.humanPlayer
            val castAbility =
                human.battlefield
                    .card("Jeskai Devotee")
                    .firstSpellAbility
                    .also { it.activatingPlayer = human }
            game.stack.spellsCastThisTurn.addAll(listOf(castAbility, castAbility))

            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { _ -> null },
                )
            val flurry = results.firstOrNull { it.abilityWordName == "Flurry" }
            assertSoftly {
                flurry.shouldNotBeNull()
                flurry.value shouldBe 2
                flurry.threshold shouldBe 2
            }
        }

        test("Coven active when controller has 3 different-power creatures emits per-controller entry") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Sungold Sentinel", human, ZoneType.Battlefield) // 3/2
                    addCard("Grizzly Bears", human, ZoneType.Battlefield) // 2/2
                    addCard("Savannah Lions", human, ZoneType.Battlefield) // 2/1, but power=2 same as Bears
                    // Need a third distinct power — add a 1-power creature.
                    addCard("Soul Warden", human, ZoneType.Battlefield) // 1/1
                }
            val human = game.humanPlayer
            val sentinel =
                human.battlefield.card("Sungold Sentinel")
            val sentinelIid = b.instanceId(sentinel)

            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { _ -> null },
                )

            val coven = results.firstOrNull { it.abilityWordName == "Coven" }
            assertSoftly {
                coven.shouldNotBeNull()
                coven.affectorId shouldBe 1
                coven.affectedIds shouldContain sentinelIid
                coven.value shouldBe null
                coven.threshold shouldBe null
            }
        }

        test("Coven inactive when only 2 different powers emits no entry") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Sungold Sentinel", human, ZoneType.Battlefield)
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val human = game.humanPlayer
            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { _ -> null },
                )
            results.filter { it.abilityWordName == "Coven" }.shouldBeEmpty()
        }

        test("Disappear active after a permanent leaves controller battlefield this turn") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Rat King, Verminister", human, ZoneType.Battlefield)
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val human = game.humanPlayer
            val rat =
                human.battlefield.card("Rat King, Verminister")
            val ratIid = b.instanceId(rat)

            // Move Bears to graveyard to satisfy Revolt (permanent left battlefield this turn).
            val bears = human.battlefield.card("Grizzly Bears")
            game.action.moveToGraveyard(bears, null)

            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { _ -> null },
                )

            val disappear = results.firstOrNull { it.abilityWordName == "Disappear" }
            assertSoftly {
                disappear.shouldNotBeNull()
                disappear.affectorId shouldBe 1
                disappear.affectedIds shouldContain ratIid
            }
        }

        test("Disappear inactive when no permanent left battlefield this turn") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Rat King, Verminister", human, ZoneType.Battlefield)
                }
            val human = game.humanPlayer
            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { _ -> null },
                )
            results.filter { it.abilityWordName == "Disappear" }.shouldBeEmpty()
        }

        test("Infusion source with life gained emits Infusion marker + LifeGainedThisTurn helper") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Poisoner's Apprentice", human, ZoneType.Battlefield)
                }
            val human = game.humanPlayer
            human.lifeGainedThisTurn = 3
            val pois =
                human.battlefield.card("Poisoner's Apprentice")
            val poisIid = b.instanceId(pois)

            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { card ->
                        val grpId = b.cardRepository.findGrpIdByName(card.name) ?: 0
                        b.abilityRegistryFor(card, b.cardRepository.findByGrpId(grpId))
                    },
                )

            val marker = results.firstOrNull { it.abilityWordName == "Infusion" }
            val helper = results.firstOrNull { it.abilityWordName == "LifeGainedThisTurn" }
            assertSoftly {
                marker.shouldNotBeNull()
                marker.affectorId shouldBe 1
                marker.affectedIds shouldContain poisIid
                marker.value shouldBe null
                helper.shouldNotBeNull()
                helper.value shouldBe 3
                helper.affectedIds shouldContain poisIid
            }
        }

        test("Infusion source without life gain emits no Infusion marker and no LifeGainedThisTurn helper") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Poisoner's Apprentice", human, ZoneType.Battlefield)
                }
            val human = game.humanPlayer
            // lifeGainedThisTurn defaults to 0 — Infusion condition not active, marker omitted.
            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { _ -> null },
                )
            results.filter { it.abilityWordName == "Infusion" }.shouldBeEmpty()
            results.filter { it.abilityWordName == "LifeGainedThisTurn" }.shouldBeEmpty()
        }

        test("Raid card in hand after declaring an attacker emits keyword-only AbilityWordActive on the hand iid") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Rigging Runner", human, ZoneType.Hand)
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val human = game.humanPlayer
            val ai = game.registeredPlayers.first { it != human }
            val attacker =
                human.battlefield.card("Grizzly Bears")
            human.addCreaturesAttackedThisTurn(attacker, ai)

            val runner =
                human.hand.card("Rigging Runner")
            val runnerIid = b.instanceId(runner)

            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                    handCards = human.getZone(ZoneType.Hand).cards.toList(),
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { _ -> null },
                )

            val raid = results.firstOrNull { it.abilityWordName == "Raid" }
            assertSoftly {
                raid.shouldNotBeNull()
                raid.affectorId shouldBe 1
                raid.affectedIds shouldContain runnerIid
            }
        }

        test("Infusion card in hand with life gained emits Infusion marker + LifeGainedThisTurn helper on hand iid") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Poisoner's Apprentice", human, ZoneType.Hand)
                }
            val human = game.humanPlayer
            human.lifeGainedThisTurn = 4
            val pois =
                human.hand.card("Poisoner's Apprentice")
            val poisIid = b.instanceId(pois)

            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = emptyList(),
                    handCards = human.getZone(ZoneType.Hand).cards.toList(),
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { card ->
                        val grpId = b.cardRepository.findGrpIdByName(card.name) ?: 0
                        b.abilityRegistryFor(card, b.cardRepository.findByGrpId(grpId))
                    },
                )

            val marker = results.firstOrNull { it.abilityWordName == "Infusion" }
            val helper = results.firstOrNull { it.abilityWordName == "LifeGainedThisTurn" }
            assertSoftly {
                marker.shouldNotBeNull()
                marker.affectedIds shouldContain poisIid
                helper.shouldNotBeNull()
                helper.value shouldBe 4
                helper.affectedIds shouldContain poisIid
            }
        }

        test("Raid card after declaring an attacker emits keyword-only AbilityWordActive") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Rigging Runner", human, ZoneType.Battlefield)
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val human = game.humanPlayer
            val ai = game.registeredPlayers.first { it != human }
            val attacker =
                human.battlefield.card("Grizzly Bears")
            human.addCreaturesAttackedThisTurn(attacker, ai)

            val runner =
                human.battlefield.card("Rigging Runner")
            val runnerIid = b.instanceId(runner)

            val results =
                AbilityWordScanner.scan(
                    battlefieldCards = human.getZone(ZoneType.Battlefield).cards.toList(),
                    instanceIdResolver = { fid -> b.getOrAllocInstanceId(fid) },
                    registryResolver = { _ -> null },
                )

            val raid = results.firstOrNull { it.abilityWordName == "Raid" }
            assertSoftly {
                raid.shouldNotBeNull()
                raid.affectorId shouldBe 1
                raid.affectedIds shouldContain runnerIid
                raid.value shouldBe null
                raid.threshold shouldBe null
            }
        }
    })

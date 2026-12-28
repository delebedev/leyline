package leyline.board.annotations

import forge.game.ability.AbilityKey
import forge.game.card.CounterEnumType
import forge.game.card.CounterKeywordType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import leyline.config.EngineSettings
import leyline.testkit.BoardTest
import leyline.testkit.detail
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CounterType
import wotc.mtgo.gre.external.messaging.Messages.KeyValuePairValueType

class PermanentCounterAnnotationTest :
    BoardTest({
        // protocol: Counter.persistent Counter.change-rows
        test("Forge enum counters publish exactly the named GRE type when represented") {
            val board = startWithBoard { _, _, _ -> }
            val creature = board.addCard("Grizzly Bears", board.human)
            val arenaCounters = CounterType.entries.filter { it != CounterType.UNRECOGNIZED && it.number != 0 }
            for (forgeCounter in CounterEnumType.entries) {
                withClue(forgeCounter.name) {
                    val expected =
                        arenaCounters.singleOrNull { it.name.substringBefore('_').equals(forgeCounter.name, ignoreCase = true) }
                    val expectedValues = listOfNotNull(expected?.let { listOf(it.number) })
                    assertSoftly {
                        val added =
                            board.snapshotDiff {
                                creature.addCounterInternal(forgeCounter, 2, board.human, true, null, AbilityKey.newMap())
                            }
                        creature.getCounters(forgeCounter) shouldBe 2
                        val addedRows = added.annotationsList.filter { AnnotationType.CounterAdded in it.typeList }
                        val persistentRows = added.persistentAnnotationsList.filter { AnnotationType.Counter_803b in it.typeList }
                        addedRows.map { it.detail("counter_type")?.valueInt32List } shouldBe expectedValues
                        persistentRows.map { it.detail("counter_type")?.valueInt32List } shouldBe expectedValues
                        added.gameObjectsList.sumOf { it.forgeCountersCount } shouldBe 0
                        val removed = board.snapshotDiff { creature.subtractCounter(forgeCounter, 2, board.human) }
                        creature.getCounters(forgeCounter) shouldBe 0
                        removed.annotationsList
                            .filter { AnnotationType.CounterRemoved in it.typeList }
                            .map { it.detail("counter_type")?.valueInt32List } shouldBe expectedValues
                    }
                }
            }
        }

        test("keyword counters retain their numeric type beside an unsupported counter") {
            val board = startWithBoard { _, _, _ -> }
            val creature = board.addCard("Grizzly Bears", board.human)
            val firstStrike = CounterKeywordType.get("First Strike")
            val added =
                board.snapshotDiff {
                    creature.addCounterInternal(firstStrike, 1, board.human, true, null, AbilityKey.newMap())
                    creature.addCounterInternal(CounterEnumType.ODOR, 1, board.human, true, null, AbilityKey.newMap())
                }
            val removed =
                board.snapshotDiff {
                    creature.subtractCounter(firstStrike, 1, board.human)
                    creature.subtractCounter(CounterEnumType.ODOR, 1, board.human)
                }
            assertSoftly {
                added.annotationsList.filter { AnnotationType.CounterAdded in it.typeList }.map { it.detail("counter_type")?.type } shouldBe
                    listOf(KeyValuePairValueType.Int32)
                added.persistentAnnotationsList
                    .filter { AnnotationType.Counter_803b in it.typeList }
                    .map { it.detailInt("counter_type") } shouldBe listOf(CounterType.FirstStrike.number)
                removed.annotationsList
                    .filter { AnnotationType.CounterRemoved in it.typeList }
                    .map { it.detailInt("counter_type") } shouldBe listOf(CounterType.FirstStrike.number)
            }
        }

        test("puzzle seeding publishes only representable counters on a permanent") {
            val board =
                startPuzzleAtMain1(
                    """
                    [metadata]
                    Name:Permanent counter totals
                    Goal:Survive
                    Turns:2
                    [state]
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Grizzly Bears|Counters:P1P0=2,ODOR=1
                    humanlibrary=Forest;Forest
                    ailibrary=Island;Island
                    """.trimIndent(),
                )
            val bear = board.human.battlefield.card("Grizzly Bears")
            val rows =
                board.bridge
                    .projectionStateSnapshot()
                    .persistentAnnotations.activeAnnotations.values
                    .filter { AnnotationType.Counter_803b in it.typeList }
            assertSoftly {
                bear.getCounters(CounterEnumType.ODOR) shouldBe 1
                rows.map { it.affectedIdsList.single() } shouldBe listOf(board.instanceId(bear.id))
                rows.map { it.detailInt("counter_type") to it.detailInt("count") } shouldBe listOf(CounterType.P1P0.number to 2)
            }
        }

        test("embedded counter totals track public objects and seats without disclosing hidden objects") {
            val board =
                startPuzzleAtMain1(
                    """
                    [metadata]
                    Name:Embedded counter totals
                    Goal:Survive
                    Turns:2
                    [state]
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Grizzly Bears
                    humanlibrary=Forest;Forest
                    aihand=Shivan Dragon
                    ailibrary=Mountain;Mountain
                    """.trimIndent(),
                    EngineSettings(publishForgeCounters = true),
                )
            val bear = board.human.battlefield.card("Grizzly Bears")
            val hidden = board.ai.hand.card("Shivan Dragon")
            val bearId = board.instanceId(bear.id)
            val hiddenId = board.instanceId(hidden.id)
            val added =
                board.snapshotDiff {
                    bear.addCounterInternal(CounterEnumType.P1P1, 1, board.human, true, null, AbilityKey.newMap())
                    bear.addCounterInternal(CounterEnumType.ODOR, 1, board.human, true, null, AbilityKey.newMap())
                    bear.addCounterInternal(CounterEnumType.P2P0, 2, board.human, true, null, AbilityKey.newMap())
                    hidden.addCounterInternal(CounterEnumType.ODOR, 3, board.human, true, null, AbilityKey.newMap())
                    board.human.setCounters(CounterEnumType.RAD, 2, board.human, true)
                }
            val counters = added.gameObjectsList.single { it.instanceId == bearId }.forgeCountersList
            val seat = added.playersList.single { it.systemSeatNumber == 1 }
            assertSoftly {
                hidden.getCounters(CounterEnumType.ODOR) shouldBe 3
                added.gameObjectsList.none { it.instanceId == hiddenId && it.forgeCountersCount > 0 } shouldBe true
                counters.map { Triple(it.key, it.name, it.count) } shouldBe
                    listOf(Triple("enum:ODOR", "Odor", 1), Triple("enum:P2P0", "+2/+0", 2))
                seat.forgeCountersList.single().let { it.key to it.count } shouldBe ("enum:RAD" to 2)
            }
            val faceDown = board.snapshotDiff { bear.turnFaceDown() shouldBe true }
            assertSoftly {
                val obj = faceDown.gameObjectsList.single { it.instanceId == bearId }
                obj.isFacedown shouldBe true
                obj.forgeCountersList shouldBe counters
            }
            val cleared =
                board.snapshotDiff {
                    bear.subtractCounter(CounterEnumType.ODOR, 1, board.human)
                    bear.subtractCounter(CounterEnumType.P2P0, 2, board.human)
                    board.human.setCounters(CounterEnumType.RAD, 0, board.human, true)
                }
            assertSoftly {
                cleared.gameObjectsList.single { it.instanceId == bearId }.forgeCountersList shouldBe emptyList()
                cleared.playersList.single { it.systemSeatNumber == 1 }.forgeCountersList shouldBe emptyList()
            }
        }
    })

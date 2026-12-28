package leyline.board.annotations

import forge.game.ability.AbilityKey
import forge.game.card.CounterEnumType
import forge.game.card.CounterKeywordType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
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
    })

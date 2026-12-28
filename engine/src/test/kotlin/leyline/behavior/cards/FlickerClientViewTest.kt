package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.mapping.ZoneIds
import leyline.testkit.ClientAccumulator
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.annotationsOfType
import leyline.testkit.detail
import leyline.testkit.detailInt
import leyline.testkit.gameStateMessages
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CounterType
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.KeyValuePairValueType

/** A permanent that leaves and returns gets a new instance id; the client must receive its object. */
class FlickerClientViewTest :
    SessionTest({
        // protocol: Counter.persistent Counter.change-rows
        session(
            "Lightning Serpent cast for X=2 publishes two +1/+0 counters on its battlefield identity",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Lightning Serpent
                humanbattlefield=Mountain;Mountain;Mountain
                humanlibrary=Mountain;Mountain
                ailibrary=Island;Island
                """,
            fullControl = true,
        ) {
            holdNextNumericInput()
            castSpellByName("Lightning Serpent").shouldBeTrue()
            respondToNumericInput(2)
            passUntilResolved()
            val serpent = human.battlefield.iid("Lightning Serpent")
            human.battlefield.card("Lightning Serpent").netPower shouldBe 4
            val added = allMessages.annotationsOfType(AnnotationType.CounterAdded).single { serpent in it.affectedIdsList }
            val persistent =
                allMessages.persistentAnnotationsOfType(AnnotationType.Counter_803b).singleOrNull { serpent in it.affectedIdsList }
            assertSoftly {
                added.detail("counter_type")?.type shouldBe KeyValuePairValueType.Int32
                added.detail("counter_type")?.valueInt32List shouldBe listOf(CounterType.P1P0.number)
                added.detailInt("transaction_amount") shouldBe 2
                persistent?.detailInt("counter_type") shouldBe CounterType.P1P0.number
                persistent?.detailInt("count") shouldBe 2
            }
        }

        /** Reads the client view right after the GSM that returns the permanent to the battlefield. */
        fun MatchFlowHarness.assertReturnedObjectSent(originalIid: Int) {
            val returnIndex =
                allMessages.indexOfFirst { message ->
                    message.hasGameStateMessage() &&
                        message.gameStateMessage.annotationsList.any {
                            AnnotationType.ZoneTransfer_af5a in it.typeList &&
                                it.detail("zone_dest")?.getValueInt32(0) == ZoneIds.BATTLEFIELD
                        }
                }
            returnIndex shouldBeGreaterThanOrEqual 0
            val returnedIid =
                allMessages[returnIndex]
                    .gameStateMessage.annotationsList
                    .first {
                        AnnotationType.ZoneTransfer_af5a in it.typeList &&
                            it.detail("zone_dest")?.getValueInt32(0) == ZoneIds.BATTLEFIELD
                    }.affectedIdsList
                    .single()
            val client = ClientAccumulator().apply { processAll(allMessages.take(returnIndex + 1)) }
            val battlefield = client.zones.getValue(ZoneIds.BATTLEFIELD).objectInstanceIdsList
            assertSoftly {
                returnedIid shouldNotBe originalIid
                battlefield shouldContain returnedIid
                battlefield shouldNotContain originalIid
                client.objects[returnedIid].shouldNotBeNull().zoneId shouldBe ZoneIds.BATTLEFIELD
            }
        }

        // protocol: Counter.lifecycle
        session(
            "Cloudshift retires Star Pupil's counter and the returning Pupil gets its own",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Star Pupil;Cloudshift
                humanbattlefield=Plains;Plains
                humanlibrary=Plains;Plains;Plains
                ailibrary=Island;Island;Island
                """.trimIndent(),
            fullControl = true,
        ) {
            castSpellByName("Star Pupil").shouldBeTrue()
            passUntilResolved()
            val original = human.battlefield.iid("Star Pupil")
            val first = allMessages.persistentAnnotationsOfType(AnnotationType.Counter_803b).single()
            first.affectedIdsList shouldBe listOf(original)
            castSpellByName("Cloudshift").shouldBeTrue()
            selectTargets(listOf(original))
            passUntilResolved()
            val returned = human.battlefield.iid("Star Pupil")
            val arrival =
                allMessages.gameStateMessages().first { state ->
                    state.zonesList.any { it.zoneId == ZoneIds.BATTLEFIELD && returned in it.objectInstanceIdsList }
                }
            val second = allMessages.persistentAnnotationsOfType(AnnotationType.Counter_803b).single { returned in it.affectedIdsList }
            assertSoftly {
                returned shouldNotBe original
                arrival.diffDeletedPersistentAnnotationIdsList shouldContain first.id
                second.id shouldNotBe first.id
                second.detailInt("count") shouldBe 1
                arrival.diffDeletedPersistentAnnotationIdsList shouldNotContain second.id
                arrival.annotationsList.single { AnnotationType.CounterAdded in it.typeList }.affectedIdsList shouldBe listOf(returned)
            }
        }

        // protocol: Counter.lifecycle, Counter.change-rows
        session(
            "Charitable Levy reports its third counter on the departing permanent, not its graveyard identity",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Dark Ritual
                humanbattlefield=Charitable Levy|Counters:COLLECTION=2;Swamp;Swamp
                humanlibrary=Swamp;Swamp;Swamp
                ailibrary=Island;Island;Island
                """.trimIndent(),
            fullControl = true,
        ) {
            val original = human.battlefield.iid("Charitable Levy")
            castSpellByName("Dark Ritual") shouldBe true
            passUntilResolved()
            val departed = human.graveyard.iid("Charitable Levy")
            val diff =
                allMessages.gameStateMessages().single { state ->
                    state.annotationsList.any {
                        AnnotationType.ZoneTransfer_af5a in it.typeList &&
                            it.detailInt("zone_src") == ZoneIds.BATTLEFIELD &&
                            it.detailInt("zone_dest") == ZoneIds.P1_GRAVEYARD &&
                            it.affectedIdsList == listOf(departed)
                    }
                }
            val added = diff.annotationsList.single { AnnotationType.CounterAdded in it.typeList }
            assertSoftly {
                departed shouldNotBe original
                diff.type shouldBe GameStateType.Diff
                added.detailInt("transaction_amount") shouldBe 1
                diff.persistentAnnotationsList
                    .filter { AnnotationType.Counter_803b in it.typeList }
                    .flatMap { it.affectedIdsList }
                    .intersect(setOf(original, departed)) shouldBe emptySet()
                added.affectedIdsList shouldBe listOf(original)
            }
        }

        for (sick in listOf(false, true)) {
            val merchant = if (sick) "Gray Merchant of Asphodel|SummonSick" else "Gray Merchant of Asphodel"
            val entered = if (sick) "entered this turn" else "entered earlier"
            session(
                "cloudshift returns gray merchant that $entered with its object in the client view",
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=Cloudshift
                    humanbattlefield=$merchant;Plains
                    humanlibrary=Swamp;Swamp;Swamp
                    ailibrary=Island;Island;Island
                    """.trimIndent(),
            ) {
                val original = human.battlefield.iid("Gray Merchant of Asphodel")
                castSpellByName("Cloudshift").shouldBeTrue()
                selectTargets(listOf(original))
                passUntilResolved()
                assertReturnedObjectSent(original)
            }

            session(
                "aminatou minus one returns gray merchant that $entered with its object in the client view",
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Aminatou, the Fateshifter|Counters:LOYALTY=3;$merchant;Swamp
                    humanlibrary=Swamp;Swamp;Swamp
                    ailibrary=Island;Island;Island
                    """.trimIndent(),
            ) {
                val original = human.battlefield.iid("Gray Merchant of Asphodel")
                activateAbility("Aminatou, the Fateshifter", 1).shouldBeTrue()
                selectTargets(listOf(original))
                passUntilResolved()
                assertReturnedObjectSent(original)
            }
        }
    })

package leyline.session.modal

import forge.game.card.Card
import forge.game.card.CounterType
import forge.game.keyword.Keyword
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.testkit.SessionTest
import leyline.testkit.beOnBattlefieldOf
import leyline.tooling.headless.MatchFlowHarness

private fun board(
    hand: String,
    battlefield: String,
) = """
    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=$hand
    humanbattlefield=$battlefield
    humanlibrary=Island;Island;Island
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

class CopyEntryChoiceTest :
    SessionTest({
        session(
            "control: Archangel of Strife cast from hand asks for war or peace",
            fullControl = true,
            puzzle = board("Archangel of Strife", "Plains;Plains;Plains;Plains;Plains;Plains;Plains"),
        ) {
            val choice =
                castSpellUntilCastingTimeOptionsReq("Archangel of Strife") {
                    passUntilResolved()
                }.castingTimeOptionReqList.single().modalReq
            choice.modalOptionsList shouldHaveSize 2
            respondModalChoice(listOf(choice.modalOptionsList.first().grpId))
            passUntilResolved()
            "Archangel of Strife" should beOnBattlefieldOf(human)
        }

        session(
            "a copy of Archangel of Strife presents its own entry choice",
            fullControl = true,
            puzzle = board("Quantum Misalignment", "Archangel of Strife;Island;Island;Island;Island;Island"),
        ) {
            val original = human.battlefield.iid("Archangel of Strife")
            val row =
                castSpellUntilCastingTimeOptionsReq("Quantum Misalignment") {
                    selectTargets(listOf(original))
                    passUntilResolved()
                }.castingTimeOptionReqList.single()
            val drawnAtPrompt = publishedObjectIds()
            row.modalReq.modalOptionsList shouldHaveSize 2
            // the last mode, so that an answer lost for the default shows
            respondModalChoice(
                listOf(
                    row.modalReq.modalOptionsList
                        .last()
                        .grpId,
                ),
            )
            passUntilResolved()

            assertSoftly {
                drawnAtPrompt shouldNotContain row.affectedId
                human.battlefield.iid(copyOf("Archangel of Strife")) shouldBe row.affectedId
                "Archangel of Strife" should beOnBattlefieldOf(human, count = 2)
                // the original already gives war, +3/+0; peace on the copy makes it 9/9, where war again gives 12/6
                copyOf("Archangel of Strife").netPower shouldBe 9
                copyOf("Archangel of Strife").netToughness shouldBe 9
            }
        }

        session(
            "a copy of Primal Clay presents its own entry choice",
            fullControl = true,
            puzzle = board("Quantum Misalignment", "Primal Clay|Counters:P1P1=1;Island;Island;Island;Island;Island"),
        ) {
            val original = human.battlefield.iid("Primal Clay")
            val row =
                castSpellUntilCastingTimeOptionsReq("Quantum Misalignment") {
                    selectTargets(listOf(original))
                    passUntilResolved()
                }.castingTimeOptionReqList.single()
            val drawnAtPrompt = publishedObjectIds()
            row.modalReq.modalOptionsList shouldHaveSize 3
            // the last mode, so that an answer lost for the default shows
            respondModalChoice(
                listOf(
                    row.modalReq.modalOptionsList
                        .last()
                        .grpId,
                ),
            )
            passUntilResolved()

            assertSoftly {
                drawnAtPrompt shouldNotContain row.affectedId
                human.battlefield.iid(copyOf("Primal Clay")) shouldBe row.affectedId
                "Primal Clay" should beOnBattlefieldOf(human, count = 2)
                // the third mode: a 1/6 Wall with defender
                copyOf("Primal Clay").netPower shouldBe 1
                copyOf("Primal Clay").netToughness shouldBe 6
                copyOf("Primal Clay").hasKeyword(Keyword.DEFENDER) shouldBe true
            }
        }

        listOf(true, false).forEach { discards ->
            session(
                "a copy of Indominus Rex, Alpha ${if (discards) "discards a flyer" else "may discard nothing"}",
                fullControl = true,
                puzzle = board("Quantum Misalignment;Wind Drake", "Indominus Rex, Alpha;Island;Island;Island;Island;Island"),
            ) {
                val original = human.battlefield.iid("Indominus Rex, Alpha")
                val drake = human.hand.iid("Wind Drake")
                // a puzzle connects no opponent, so give the other seat a feed of its own
                bridge.cutCoordinator.registerViewer(SeatId(2))
                castSpellByName("Quantum Misalignment")
                selectTargets(listOf(original))
                passUntilResolved()
                val prompt = allMessages.last { it.hasSelectNReq() }
                val req = prompt.selectNReq
                val drawnAtPrompt = publishedObjectIds()
                val opponentFeed =
                    bridge.cutCoordinator
                        .drain(SeatId(2))
                        .flatten()
                val opponentSaw = opponentFeed.flatMap { it.gameStateMessage.gameObjectsList }.map { it.instanceId }
                respondToSelectN(if (discards) listOf(drake) else emptyList())
                passUntilResolved()
                val copy = copyOf("Indominus Rex, Alpha")

                assertSoftly {
                    req.idsList shouldContainExactly listOf(drake)
                    drawnAtPrompt shouldNotContain req.sourceId
                    opponentSaw shouldContain original
                    opponentSaw shouldNotContain req.sourceId
                    opponentSaw shouldNotContain drake
                    opponentFeed.filter { it.hasSelectNReq() }.shouldBeEmpty()
                    human.battlefield.iid(copy) shouldBe req.sourceId
                    copy.getCounters(CounterType.getType("Flying")) shouldBe if (discards) 1 else 0
                    human.getCardsIn(ZoneType.Hand).any { it.name == "Wind Drake" } shouldBe !discards
                }
            }
        }

        session(
            "a copy of Dauntless Bodyguard chooses its own creature",
            fullControl = true,
            puzzle =
                board("Quantum Misalignment", "Dauntless Bodyguard;Grizzly Bears;Island;Island;Island;Island;Island"),
        ) {
            val original = human.battlefield.iid("Dauntless Bodyguard")
            val bears = human.battlefield.iid("Grizzly Bears")
            castSpellByName("Quantum Misalignment")
            selectTargets(listOf(original))
            passUntilResolved()
            val req = allMessages.last { it.hasSelectNReq() }.selectNReq
            val drawnAtPrompt = publishedObjectIds()
            respondToSelectN(listOf(bears))
            passUntilResolved()
            val copy = copyOf("Dauntless Bodyguard")

            assertSoftly {
                drawnAtPrompt shouldNotContain req.sourceId
                human.battlefield.iid(copy) shouldBe req.sourceId
                copy.chosenCards.map { it.name } shouldContainExactly listOf("Grizzly Bears")
            }
        }

        session(
            "a copy of Scorched Ruins asks which lands to sacrifice",
            fullControl = true,
            puzzle = board("Scorched Ruins;Mythos of Illuna", "Island;Island;Island;Island;Island;Island;Plains;Plains"),
        ) {
            // played rather than set up: it sacrifices two lands as it enters
            playLand("Scorched Ruins")
            passUntilResolved()
            respondToSelectN(
                human.getCardsIn(ZoneType.Battlefield).filter { it.name == "Plains" }.map { human.battlefield.iid(it) },
            )
            passUntilResolved()
            val ruins = human.battlefield.iid("Scorched Ruins")
            castSpellByName("Mythos of Illuna")
            selectTargets(listOf(ruins))
            passUntilResolved()
            val req = allMessages.last { it.hasSelectNReq() }.selectNReq
            val drawnAtPrompt = publishedObjectIds()
            respondToSelectN(req.idsList.filter { it != ruins }.take(2))
            passUntilResolved()

            assertSoftly {
                drawnAtPrompt shouldNotContain req.sourceId
                human.battlefield.iid(copyOf("Scorched Ruins")) shouldBe req.sourceId
                "Scorched Ruins" should beOnBattlefieldOf(human, count = 2)
            }
        }
    })

private fun MatchFlowHarness.publishedObjectIds(): List<Int> =
    allMessages.flatMap { it.gameStateMessage.gameObjectsList }.map { it.instanceId }

private fun MatchFlowHarness.copyOf(name: String): Card = human.getCardsIn(ZoneType.Battlefield).single { it.name == name && it.isToken }

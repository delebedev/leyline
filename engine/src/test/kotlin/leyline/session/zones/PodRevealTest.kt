package leyline.session.zones

import forge.game.card.CardCollection
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

private fun podBoard(state: String) =
    """
    [metadata]
    Name:Pod reveals
    Players:4
    Goal:Win
    Turns:5
    HideGoal:true

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=40
    AILife=40
    p2life=40
    p3life=40
    ailibrary=Island;Island;Island
    p2library=Swamp;Swamp;Swamp
    p3library=Mountain;Mountain;Mountain
    """.trimIndent() + "\n" + state.trimIndent()

private val revealRows = setOf(AnnotationType.CardRevealed, AnnotationType.InstanceRevealedToOpponent)

private fun List<GameStateMessage>.rows() =
    flatMap { it.annotationsList + it.persistentAnnotationsList }.filter { row -> row.typeList.any { it in revealRows } }

/** Who learns a card when it is revealed at a table of four, each seat reading its own feed. */
class PodRevealTest :
    SessionTest({
        session(
            "a card revealed to one opponent stays unknown to the others",
            puzzle =
                podBoard(
                    """
                    humanhand=Forest
                    humanlibrary=Forest;Forest;Forest
                    aihand=Divination
                    """,
                ),
            fullControl = true,
        ) {
            val feeds = listOf(3, 4).map(::SeatId).onEach { bridge.cutCoordinator.registerViewer(it) }

            fun received(seat: SeatId) =
                bridge.cutCoordinator
                    .drain(seat)
                    .flatten()
                    .filter { it.hasGameStateMessage() }
                    .map { it.gameStateMessage }
            val card = ai.getZone(ZoneType.Hand).cards.single()
            val grpId = checkNotNull(bridge.cardRepository.findGrpIdByName("Divination"))

            game().action.revealTo(card, checkNotNull(bridge.getPlayer(SeatId(3))))
            playLand().shouldBeTrue()
            val learner = received(feeds[0])
            val other = received(feeds[1])
            passUntil(maxPasses = 30) { turn() > 1 }.shouldBeTrue()
            val otherLater = received(feeds[1])

            assertSoftly {
                learner.flatMap { it.gameObjectsList }.map { it.grpId } shouldContain grpId
                for ((clue, states) in listOf(
                    "in the frame" to other,
                    "later" to otherLater,
                    "host" to allMessages.map { it.gameStateMessage },
                )) {
                    withClue(clue) {
                        states.shouldNotBeEmpty()
                        states.flatMap { it.gameObjectsList }.filter { it.grpId == grpId }.shouldBeEmpty()
                        states.rows().shouldBeEmpty()
                    }
                }
            }
        }

        session(
            "a card revealed on top of a library is shown to the whole table",
            puzzle =
                podBoard(
                    """
                    humanhand=Forest
                    humanlibrary=Divination;Forest;Forest
                    """,
                ),
            fullControl = true,
        ) {
            val top = human.getZone(ZoneType.Library).cards.first { it.name == "Divination" }
            val start = messageSnapshot()
            game().action.reveal(CardCollection(top), human)
            playLand().shouldBeTrue()
            val states = messagesSince(start).filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
            val shown = states.flatMap { it.gameObjectsList }.filter { it.type == GameObjectType.RevealedCard }
            assertSoftly {
                shown.map { it.viewersList }.distinct() shouldBe listOf(listOf(2, 3, 4))
                states.rows().map { it.typeList.single() }.toSet() shouldBe setOf(AnnotationType.InstanceRevealedToOpponent)
            }
        }

        session(
            "a searched card revealed to the table names every other player and stays known",
            puzzle =
                podBoard(
                    """
                    humanhand=Lay of the Land
                    humanbattlefield=Forest
                    humanlibrary=Plains;Forest;Forest
                    """,
                ),
            fullControl = true,
        ) {
            castSpellUntilSearchReq("Lay of the Land")
            val plains = instanceIdOf("Plains", human, ZoneType.Library)
            val start = messageSnapshot()
            respondToSearch(listOf(plains))
            passUntilResolved()
            val states = messagesSince(start).filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
            val shown = states.flatMap { it.gameObjectsList }.filter { it.type == GameObjectType.RevealedCard }
            assertSoftly {
                shown.map { it.viewersList }.distinct() shouldBe listOf(listOf(2, 3, 4))
                states.rows().flatMap { it.typeList }.toSet() shouldBe revealRows
            }
        }

        session(
            "a card found and revealed from the top of a library names every other player and stays known",
            puzzle =
                podBoard(
                    """
                    humanhand=Commune with Nature
                    humanbattlefield=Forest
                    humanlibrary=Grizzly Bears;Forest;Forest;Forest;Forest;Forest
                    """,
                ),
            fullControl = true,
        ) {
            castSpellUntilSelectNReq("Commune with Nature")
            val start = messageSnapshot()
            respondToSelectN(listOf(instanceIdOf("Grizzly Bears", human, ZoneType.Library)))
            passUntilResolved()
            val states = messagesSince(start).filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
            val shown = states.flatMap { it.gameObjectsList }.filter { it.type == GameObjectType.RevealedCard }
            assertSoftly {
                shown.map { it.viewersList }.distinct() shouldBe listOf(listOf(2, 3, 4))
                states.rows().flatMap { it.typeList }.toSet() shouldBe revealRows
            }
        }

        session(
            "a Lesson fetched from the sideboard is revealed to every other player",
            puzzle =
                podBoard(
                    """
                    humanhand=Cram Session
                    humanbattlefield=Swamp;Swamp
                    humanlibrary=Swamp;Swamp;Swamp
                    humansideboard=Environmental Sciences
                    """,
                ),
        ) {
            castSpellUntilSelectNReq("Cram Session")
            val start = messageSnapshot()
            respondToSelectN(listOf(instanceIdOf("Environmental Sciences", human, ZoneType.Sideboard)))
            passUntilResolved()
            val states = messagesSince(start).filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
            val shown = states.flatMap { it.gameObjectsList }.filter { it.type == GameObjectType.RevealedCard }
            assertSoftly {
                shown.map { it.viewersList }.distinct() shouldBe listOf(listOf(2, 3, 4))
                states.rows().flatMap { it.typeList }.toSet() shouldBe revealRows
            }
        }
    })

package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest
import forge.game.zone.ZoneType as ForgeZoneType

/**
 * A pile request carries the prompt of its effect, and a face-down and face-up split marks
 * the face-down pile, which is the first group (protocol: GroupReq Uses, Piles).
 */
class PileSplitPromptTest :
    SessionTest({

        session(
            "Curator of Destinies: the face-down pile is marked and the piles end in hand and graveyard",
            puzzleFile = "data/puzzles/curator-of-destinies-face-down-pile.pzl",
        ) {
            val top = listOf("Lightning Bolt", "Counterspell", "Negate", "Brainstorm", "Ponder")
            val req = castSpellUntilGroupReq("Curator of Destinies")
            val message = allMessages.last { it.hasGroupReq() }
            val names =
                req.instanceIdsList.associateWith { id ->
                    human
                        .getZone(ForgeZoneType.Library)
                        .cards
                        .single { bridge.instanceId(it) == id }
                        .name
                }

            assertSoftly {
                message.prompt.promptId shouldBe PromptIds.GROUP_PILES_FACE_DOWN
                req.groupSpecsList shouldHaveSize 2
                req.groupSpecsList[0].isFacedown shouldBe true
                req.groupSpecsList[1].isFacedown shouldBe false
                names.values shouldContainExactlyInAnyOrder top
            }

            val faceDown = req.instanceIdsList.take(2).map(names::getValue)
            val faceUp = req.instanceIdsList.drop(2).map(names::getValue)
            respondToGroupReq(awayInstanceIds = req.instanceIdsList.drop(2), allInstanceIds = req.instanceIdsList)
            passUntil { game().stackZone.isEmpty }.shouldBeTrue()

            val hand =
                human
                    .getZone(ForgeZoneType.Hand)
                    .cards
                    .map { it.name }
                    .filter { it in top }
            val graveyard =
                human
                    .getZone(ForgeZoneType.Graveyard)
                    .cards
                    .map { it.name }
                    .filter { it in top }
            listOf(faceDown to faceUp, faceUp to faceDown).any { (kept, lost) ->
                kept.sorted() == hand.sorted() && lost.sorted() == graveyard.sorted()
            } shouldBe true
        }

        session(
            "Liliana of the Veil: separating a player's permanents uses the separate-permanents prompt",
            puzzleFile = "data/puzzles/liliana-of-the-veil-permanent-piles.pzl",
        ) {
            activateAbility("Liliana of the Veil", abilityIndex = 2).shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))
            passUntil { allMessages.any { it.hasGroupReq() } }.shouldBeTrue()
            val message = allMessages.last { it.hasGroupReq() }

            assertSoftly {
                message.prompt.promptId shouldBe PromptIds.GROUP_PILES_PERMANENTS
                message.groupReq.instanceIdsList shouldHaveSize 3
                message.groupReq.groupSpecsList.none { it.isFacedown } shouldBe true
            }
        }
    })

package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest
import leyline.testkit.after
import forge.game.zone.ZoneType as ForgeZoneType

/**
 * A pile request carries the prompt of its effect, and a face-down and face-up split marks
 * the face-down pile (protocol: GroupReq Uses, Piles). The first group answers Forge's pile 1,
 * which `FaceDown$ One` hides.
 */
class PileSplitPromptTest :
    SessionTest({

        session(
            "Curator of Destinies: the face-down pile is marked and the piles end in hand and graveyard",
            puzzleFile = "data/puzzles/curator-of-destinies-face-down-pile.pzl",
        ) {
            val top = listOf("Lightning Bolt", "Counterspell", "Negate", "Brainstorm", "Ponder")
            val slice = after { castSpellUntilGroupReq("Curator of Destinies") }
            val req = slice.expectOneGroupReq()
            val message = slice.messages.single { it.hasGroupReq() }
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

            // The AI chooser takes pile 1 only when it is not smaller, so the face-up pile goes to hand.
            val faceDown = req.instanceIdsList.take(1).map(names::getValue)
            val faceUp = req.instanceIdsList.drop(1).map(names::getValue)
            respondToGroupReq(awayInstanceIds = req.instanceIdsList.drop(1), allInstanceIds = req.instanceIdsList)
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
            assertSoftly {
                hand shouldContainExactlyInAnyOrder faceUp
                graveyard shouldContainExactlyInAnyOrder faceDown
            }
        }

        session(
            "Liliana of the Veil: separating a player's permanents uses the separate-permanents prompt",
            puzzleFile = "data/puzzles/liliana-of-the-veil-permanent-piles.pzl",
        ) {
            activateAbility("Liliana of the Veil", abilityIndex = 2).shouldBeTrue()
            val slice =
                after {
                    selectTargets(listOf(OPPONENT_SEAT))
                    passUntil { allMessages.any { it.hasGroupReq() } }.shouldBeTrue()
                }
            slice.expectOneGroupReq()
            val message = slice.messages.single { it.hasGroupReq() }

            assertSoftly {
                message.prompt.promptId shouldBe PromptIds.GROUP_PILES_PERMANENTS
                message.groupReq.instanceIdsList shouldHaveSize 3
                message.groupReq.groupSpecsList shouldHaveSize 2
                message.groupReq.groupSpecsList.none { it.isFacedown } shouldBe true
            }
        }
    })

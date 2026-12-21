package leyline.behavior.cards

import forge.card.CardStateName
import forge.game.card.Card
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.testkit.PlayerZone
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.ActionType

private fun clonePuzzle(
    battlefield: String,
    hand: String,
) = """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    removesummoningsickness=true

    humanbattlefield=$battlefield
    humanhand=$hand
    humanlibrary=Island;Island;Island
    ailibrary=Island;Island;Island
    """.trimIndent()

/** Several copies share a name, so the zone is read directly: the name lookup expects one. */
private fun PlayerZone.named(name: String): List<Card> = player.getZone(zone).cards.filter { it.name == name }

/**
 * A double-faced card that enters as a copy of another creature (Glasspool Mimic, Mirrorhall Mimic) holds
 * only the copied card's states while its own card stays double-faced. Cards Forge builds from such a copy,
 * the prepared spell of a prepare creature or a token copy, must hold the copied states alone and play as
 * the copied card; a token copy of a transforming permanent keeps both faces.
 */
class DoubleFacedCloneCopiesTest :
    SessionTest({

        session(
            "a double-faced clone of a prepared creature enters prepared and casts its own prepared spell",
            puzzle =
                clonePuzzle(
                    "Emeritus of Ideation;Island;Island;Island;Island",
                    "Glasspool Mimic",
                ),
            fullControl = true,
        ) {
            castSpellByName("Glasspool Mimic")
            passUntilResolved()
            respondToOptionalAction(accept = true)
            passUntilResolved()

            val creatures = human.battlefield.named("Emeritus of Ideation")
            creatures shouldHaveSize 2
            val mimicSpell = creatures.single { it.paperCard.name == "Glasspool Mimic" }.preparedSpell.shouldNotBeNull()
            val casts =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .filter { it.actionType == ActionType.Cast }
            casts.map { it.instanceId } shouldContainExactlyInAnyOrder human.exile.named("Ancestral Recall").map { bridge.instanceId(it) }
            casts shouldHaveSize 2

            submitAction(casts.single { it.instanceId == bridge.instanceId(mimicSpell) })
            selectTargets(listOf(SeatId(1).value))
            // The prepared spell is a copy: it is on the stack without a card in the stack zone.
            passUntil(maxPasses = 2) { game().stack.isEmpty } shouldBe true
            assertSoftly {
                isGameOver() shouldBe false
                human.getZone(ZoneType.Hand).size() shouldBe 3
                human.exile.named("Ancestral Recall") shouldHaveSize 1
            }
        }

        session(
            "a token copy of a double-faced clone of a prepared creature enters prepared and casts its own prepared spell",
            puzzle =
                clonePuzzle(
                    "Emeritus of Ideation;Island;Island;Island;Island;Island;Island;Island",
                    "Glasspool Mimic;Quasiduplicate",
                ),
            fullControl = true,
        ) {
            castSpellByName("Glasspool Mimic")
            passUntilResolved()
            respondToOptionalAction(accept = true)
            passUntilResolved()
            val mimic = human.battlefield.named("Emeritus of Ideation").single { it.paperCard.name == "Glasspool Mimic" }

            castSpellUntilSelectTargetsReq("Quasiduplicate")
            selectTargets(listOf(bridge.instanceId(mimic)))
            passUntilResolved()
            human.battlefield.named("Emeritus of Ideation") shouldHaveSize 3
            val tokenSpell =
                human.battlefield
                    .named("Emeritus of Ideation")
                    .single { it.isToken }
                    .preparedSpell
                    .shouldNotBeNull()
            human.exile.named("Ancestral Recall") shouldHaveSize 3
            val casts =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .filter { it.actionType == ActionType.Cast }
            casts.map { it.instanceId } shouldContainExactlyInAnyOrder human.exile.named("Ancestral Recall").map { bridge.instanceId(it) }

            submitAction(casts.single { it.instanceId == bridge.instanceId(tokenSpell) })
            selectTargets(listOf(SeatId(1).value))
            passUntil(maxPasses = 2) { game().stack.isEmpty } shouldBe true
            assertSoftly {
                isGameOver() shouldBe false
                human.getZone(ZoneType.Hand).size() shouldBe 3
                human.exile.named("Ancestral Recall") shouldHaveSize 2
            }
        }

        session(
            "a transforming clone of a prepared creature offers its own prepared spell",
            puzzle =
                clonePuzzle(
                    "Honorbound Page;Island;Island;Island;Island",
                    "Mirrorhall Mimic",
                ),
            fullControl = true,
        ) {
            castSpellByName("Mirrorhall Mimic")
            passUntilResolved()
            respondToOptionalAction(accept = true)
            passUntilResolved()

            human.battlefield.named("Honorbound Page") shouldHaveSize 2
            val copies = human.exile.named("Forum's Favor")
            copies shouldHaveSize 2
            val castable =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq
                    .let { it.actionsList + it.inactiveActionsList }
                    .filter { it.actionType == ActionType.Cast }
                    .map { it.instanceId }
            assertSoftly {
                isGameOver() shouldBe false
                castable shouldContainExactlyInAnyOrder copies.map { bridge.instanceId(it) }
            }
        }

        session(
            "a token copy of a double-faced clone of an adventure creature keeps the adventure and dies as a copy",
            puzzle =
                clonePuzzle(
                    "Bonecrusher Giant;Island;Island;Island;Island;Island;Island;Swamp;Swamp;Swamp",
                    "Glasspool Mimic;Quasiduplicate;Murder",
                ),
            fullControl = true,
        ) {
            castSpellByName("Glasspool Mimic")
            passUntilResolved()
            respondToOptionalAction(accept = true)
            passUntilResolved()
            val mimic = human.battlefield.named("Bonecrusher Giant").single { it.paperCard.name == "Glasspool Mimic" }

            castSpellUntilSelectTargetsReq("Quasiduplicate")
            selectTargets(listOf(bridge.instanceId(mimic)))
            passUntilResolved()
            val token = human.battlefield.named("Bonecrusher Giant").single { it.isToken }
            assertSoftly {
                token.hasState(CardStateName.Secondary).shouldBeTrue()
                token.isTransformable.shouldBeFalse()
            }

            castSpellUntilSelectTargetsReq("Murder")
            selectTargets(listOf(bridge.instanceId(token)))
            passUntil(maxPasses = 4) { game().stack.isEmpty } shouldBe true
            assertSoftly {
                isGameOver() shouldBe false
                human.battlefield.named("Bonecrusher Giant") shouldHaveSize 2
                // Bonecrusher Giant's trigger: targeted by a spell, it deals 2 damage to that spell's controller,
                // once for Quasiduplicate targeting the clone and once for Murder targeting the token.
                human.life shouldBe 16
            }
        }

        session(
            "a token copy of a transformed permanent keeps both faces with its back face up",
            puzzle =
                clonePuzzle(
                    "Delver of Secrets|Transformed;Island;Island;Island",
                    "Quasiduplicate",
                ),
            fullControl = true,
        ) {
            castSpellUntilSelectTargetsReq("Quasiduplicate")
            selectTargets(listOf(human.battlefield.iid("Insectile Aberration")))
            passUntilResolved()
            val token = human.battlefield.named("Insectile Aberration").single { it.isToken }
            assertSoftly {
                token.isTransformable.shouldBeTrue()
                token.isBackSide.shouldBeTrue()
                token.getState(CardStateName.Original).name shouldBe "Delver of Secrets"
            }
        }

        session(
            "a token copy of a face-down double-faced creature enters as a nameless 2/2 and play goes on",
            puzzle = clonePuzzle("Delver of Secrets;Island;Island;Island", "Quasiduplicate"),
            fullControl = true,
        ) {
            val delver = human.battlefield.named("Delver of Secrets").single()
            delver.turnFaceDown(true)
            castSpellUntilSelectTargetsReq("Quasiduplicate")
            selectTargets(listOf(bridge.instanceId(delver)))
            passUntilResolved()
            val token = human.getZone(ZoneType.Battlefield).cards.single { it.isToken }
            assertSoftly {
                isGameOver() shouldBe false
                // CR 707.2: the copy takes the face-down characteristics and is face up
                token.name shouldBe ""
                token.netPower shouldBe 2
                token.netToughness shouldBe 2
            }
        }
    })

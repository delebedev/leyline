package leyline.mechanics.transform

import forge.card.CardStateName
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.handoff.TargetToggleValue
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.awaitFreshPending
import leyline.testkit.BoardTest
import leyline.testkit.humanPlayer
import leyline.testkit.submitTestAction

// Each interaction must succeed before the next command can be submitted.
@Suppress("MissingAssertSoftly")
class DfcTransformBridgeTest :
    BoardTest({

        test("activated transform resolves through bridge") {
            val (b, game, _) = startPuzzleAtMain1(DFC_TRANSFORM_PUZZLE)
            val player = game.humanPlayer
            val curtains =
                player
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.name == "Concealing Curtains" }

            val abilities =
                curtains.spellAbilities.filter {
                    it.isActivatedAbility && !it.isManaAbility()
                }
            abilities.shouldNotBeEmpty()

            val pending = awaitFreshPending(b, null)
            pending.shouldNotBeNull()

            val submitted =
                b.submitTestAction(
                    pending.actionId,
                    PlayerAction.ActivateAbility(ForgeCardId(curtains.id), 0),
                )
            submitted.shouldBeTrue()

            val pending2 = awaitFreshPending(b, pending.actionId)
            pending2.shouldNotBeNull()
            b
                .submitTestAction(
                    pending2.actionId,
                    PlayerAction.PassPriority,
                ).shouldBeTrue()

            // The transform trigger's target request is the engine's next stop: no priority
            // is offered while it is open.
            b.awaitSeatHorizonWithTimeout(SeatId(1), 15_000, ignoredActionId = pending2.actionId).shouldBeTrue()
            val targeting = b.cutCoordinator.targeting
            val targetPrompt = targeting.current().shouldNotBeNull()
            b.actionBridge(SeatId(1)).getPending()?.takeUnless { it.future.isDone } shouldBe null
            val selected =
                targeting
                    .submitToggle(
                        targetPrompt.interactionId,
                        targetPrompt.gameStateId,
                        targetPrompt.targetIndex,
                        listOf(TargetToggleValue(2, selected = true)),
                    ).shouldNotBeNull()
            b.cutCoordinator.drain(SeatId(1))
            targeting.acknowledgeDelivery(selected.interactionId, checkNotNull(selected.deliveryToken)).shouldBeTrue()
            val selectedPrompt = targeting.current().shouldNotBeNull()
            val submittedTargets =
                targeting.submitTargets(selectedPrompt.interactionId, selectedPrompt.gameStateId).shouldNotBeNull()
            b.cutCoordinator.drain(SeatId(1))
            targeting.acknowledgeDelivery(submittedTargets.interactionId, checkNotNull(submittedTargets.deliveryToken)).shouldBeTrue()
            awaitFreshPending(b, pending2.actionId).shouldNotBeNull()

            assertSoftly {
                curtains.isBackSide shouldBe true
                curtains.currentStateName shouldBe CardStateName.Backside
                curtains.name shouldBe "Revealing Eye"
            }
        }
    })

private val DFC_TRANSFORM_PUZZLE =
    """
    [metadata]
    Name:DFC Transform Test
    Goal:Win
    Turns:1
    Difficulty:Tutorial
    Description:Activate Concealing Curtains transform ability

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanbattlefield=Concealing Curtains;Swamp;Swamp;Swamp
    aibattlefield=Runeclaw Bear
    """.trimIndent()

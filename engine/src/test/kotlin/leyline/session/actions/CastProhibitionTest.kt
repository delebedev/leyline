package leyline.session.actions

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf
import leyline.testkit.performAction
import wotc.mtgo.gre.external.messaging.Messages.ActionType

class CastProhibitionTest :
    SessionTest({
        for (restricted in listOf(true, false)) {
            session(
                "Rule of Law removes only the second legal cast from the priority binding: $restricted",
                fullControl = true,
                puzzle = """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    aibattlefield=${if (restricted) "Rule of Law" else ""}
                    humanbattlefield=Forest;Plains;Swamp;Swamp
                    humanhand=Fog;Holy Day;Murder
                    humanlibrary=Forest;Forest;Forest
                    ailibrary=Forest;Forest;Forest
                """,
            ) {
                val second = human.hand.iid("Holy Day")
                val noTarget = human.hand.iid("Murder")
                val before = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq
                val active = before.actionsList.single { it.actionType == ActionType.Cast && it.instanceId == second }
                before.inactiveActionsList
                    .single { it.actionType == ActionType.Cast && it.instanceId == noTarget }
                    .disqualifyingSourceId shouldBe 0
                castSpellByName("Fog") shouldBe true
                passUntilResolved()
                "Fog" should beInGraveyardOf(human)
                human.spellsCastThisTurn shouldBe 1

                val after = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq
                val pending = checkNotNull(bridge.actionBridge(seatId).getPending())
                val bound = bridge.cutCoordinator.actions.actionOffersForTest(pending.actionId)
                if (restricted) {
                    val source = ai.battlefield.iid("Rule of Law")
                    // protocol: ActionsAvailableReq.inactive-no-execution, ActionsAvailableReq.resp-offered
                    assertSoftly {
                        after.actionsList.none { it.instanceId == second } shouldBe true
                        bound.none { it.action.instanceId == second } shouldBe true
                        after.inactiveActionsList.none { it.instanceId == noTarget } shouldBe true
                        after.inactiveActionsList.singleOrNull { it.actionType == ActionType.Cast && it.instanceId == second } shouldBe
                            active
                                .toBuilder()
                                .clearShouldStop()
                                .clearAutoTapSolution()
                                .clearTargets()
                                .clearManaPaymentOptions()
                                .clearManaSelections()
                                .setDisqualifyingSourceId(source)
                                .build()
                    }
                    send(
                        submitWithGsId(
                            performAction {
                                actionType = ActionType.Cast
                                instanceId = second
                                grpId = active.grpId
                            },
                        ),
                    )
                    drainSink()
                    assertSoftly {
                        bridge.actionBridge(seatId).getPending()?.actionId shouldBe pending.actionId
                        human.hand.iid("Holy Day") shouldBe second
                        human.spellsCastThisTurn shouldBe 1
                        game().stack.isEmpty shouldBe true
                        bridge.hasPendingNonActionInteraction() shouldBe false
                    }
                } else {
                    after.actionsList.single { it.actionType == ActionType.Cast && it.instanceId == second } shouldBe active
                    submitAction(active)
                    passUntilResolved()
                    assertSoftly {
                        "Holy Day" should beInGraveyardOf(human)
                        human.spellsCastThisTurn shouldBe 2
                    }
                }
            }
        }
    })

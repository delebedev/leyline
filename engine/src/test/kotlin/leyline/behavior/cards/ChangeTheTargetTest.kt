package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.cancelActionReq
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/**
 * "Change the target" takes another legal target if there is one (CR 115.7a), so the old target is
 * not offered and the choice cannot be cancelled. "You may choose new targets" can be backed out of.
 */
class ChangeTheTargetTest :
    SessionTest({
        fun puzzle(hand: String) =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=$hand
            humanbattlefield=Mountain;Mountain;Mountain;Mountain;Mountain;Island;Island;Island;Island;Island;Island
            humanlibrary=Mountain
            aibattlefield=Grizzly Bears
            ailibrary=Forest
            """

        fun GREToClientMessage.offered() = selectTargetsReq.targetsList.flatMap { group -> group.targetsList.map { it.targetInstanceId } }

        fun MatchFlowHarness.topSpell() = bridge.instanceId(game().stack.first().sourceCard)

        fun MatchFlowHarness.castAt(
            spell: String,
            target: Int,
        ): Int {
            castSpellByName(spell).shouldBeTrue()
            selectTargets(listOf(target))
            return topSpell()
        }

        /** Casts [spell] at the spell [target] and returns the request for that spell's new target. */
        fun MatchFlowHarness.newTargetRequest(
            spell: String,
            target: Int,
        ): GREToClientMessage {
            castAt(spell, target)
            val start = messageSnapshot()
            passUntil(maxPasses = 5) {
                messagesSince(start).any { it.hasSelectTargetsReq() || it.type == GREMessageType.OptionalActionMessage_695e }
            }.shouldBeTrue()
            if (messagesSince(start).none { it.hasSelectTargetsReq() }) {
                respondToOptionalAction(accept = true)
                passUntil(maxPasses = 5) { messagesSince(start).any { it.hasSelectTargetsReq() } }.shouldBeTrue()
            }
            return messagesSince(start).last { it.hasSelectTargetsReq() }
        }

        /** A refused cancel publishes nothing, so it is sent without waiting for a reply. */
        fun MatchFlowHarness.refusedCancel() = send(submitWithGsId(cancelActionReq()))

        session("a changed target cannot stay on the same player", puzzle = puzzle("Shock;Deflection"), fullControl = true) {
            val bears = ai.battlefield.iid("Grizzly Bears")
            val request = newTargetRequest("Deflection", castAt("Shock", OPPONENT_SEAT))

            assertSoftly {
                request.offered() shouldContainExactlyInAnyOrder listOf(HUMAN_SEAT, bears)
                request.allowCancel shouldBe AllowCancel.No_a526
            }

            refusedCancel()
            selectTargets(listOf(bears))
            passUntil(maxPasses = 10) { game().stack.isEmpty }.shouldBeTrue()
            assertSoftly {
                ai.graveyard.card("Grizzly Bears")
                human.life shouldBe 20
                ai.life shouldBe 20
            }
        }

        session(
            "a changed spell target cannot stay on the same spell",
            puzzle = puzzle("Shock;Lightning Bolt;Counterspell;Deflection"),
            fullControl = true,
        ) {
            val shock = castAt("Shock", OPPONENT_SEAT)
            val bolt = castAt("Lightning Bolt", OPPONENT_SEAT)
            val request = newTargetRequest("Deflection", castAt("Counterspell", shock))

            assertSoftly {
                request.offered() shouldContain bolt
                request.offered() shouldNotContain shock
                request.allowCancel shouldBe AllowCancel.No_a526
            }

            refusedCancel()
            selectTargets(listOf(bolt))
            passUntil(maxPasses = 10) { game().stack.isEmpty }.shouldBeTrue()
            ai.life shouldBe 18
        }

        session(
            "a changed 'spell or creature' target cannot stay on the same spell",
            puzzle = puzzle("Shock;Unsubstantiate;Deflection"),
            fullControl = true,
        ) {
            val bears = ai.battlefield.iid("Grizzly Bears")
            val shock = castAt("Shock", OPPONENT_SEAT)
            val request = newTargetRequest("Deflection", castAt("Unsubstantiate", shock))

            assertSoftly {
                request.offered() shouldContain bears
                request.offered() shouldNotContain shock
                request.allowCancel shouldBe AllowCancel.No_a526
            }

            refusedCancel()
            selectTargets(listOf(bears))
            passUntil(maxPasses = 10) { game().stack.isEmpty }.shouldBeTrue()
            assertSoftly {
                ai.hand.card("Grizzly Bears")
                ai.life shouldBe 18
            }
        }

        session("optional new targets can be backed out of", puzzle = puzzle("Shock;Deflecting Swat"), fullControl = true) {
            val request = newTargetRequest("Deflecting Swat", castAt("Shock", OPPONENT_SEAT))

            assertSoftly {
                request.offered() shouldContain OPPONENT_SEAT
                request.allowCancel shouldBe AllowCancel.Abort
            }

            cancelAction()
            passUntil(maxPasses = 10) { game().stack.isEmpty }.shouldBeTrue()
            ai.life shouldBe 18
        }

        session(
            "a spell whose only legal target is the opponent can still be cancelled",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Bump in the Night
                humanbattlefield=Swamp
                humanlibrary=Swamp
                ailibrary=Forest
                """,
        ) {
            castSpellByName("Bump in the Night").shouldBeTrue()
            allMessages.last { it.hasSelectTargetsReq() }.allowCancel shouldBe AllowCancel.Abort

            cancelAction()
            game().stack.isEmpty.shouldBeTrue()
            human.hand.card("Bump in the Night")
        }

        session(
            "the targets of a discovered spell can still be cancelled, and the card goes to hand",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Hidden Courtyard;Plains;Plains;Plains;Plains;Plains
                humanlibrary=Shock;Plains;Plains;Plains
                aibattlefield=Grizzly Bears
                ailibrary=Forest
                """,
        ) {
            activateAbility("Hidden Courtyard").shouldBeTrue()
            val offeredCast =
                allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.single {
                    it.actionType == ActionType.Cast
                }
            submitAction(offeredCast)
            allMessages.last { it.hasSelectTargetsReq() }.allowCancel shouldBe AllowCancel.Abort

            cancelAction()
            passUntil(maxPasses = 10) { game().stack.isEmpty }.shouldBeTrue()
            human.hand.card("Shock")
        }

        session(
            "the stack target of a discovered spell can still be cancelled, and the card goes to hand",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Lightning Bolt;Murder
                humanbattlefield=Primordial Gnawer;Mountain;Swamp;Swamp;Swamp
                humanlibrary=Counterspell;Plains;Plains;Plains
                ailibrary=Forest
                """,
            fullControl = true,
        ) {
            castAt("Lightning Bolt", OPPONENT_SEAT)
            castAt("Murder", human.battlefield.iid("Primordial Gnawer"))
            val start = messageSnapshot()

            fun discoveredCast() =
                messagesSince(start)
                    .lastOrNull { it.hasActionsAvailableReq() }
                    ?.actionsAvailableReq
                    ?.actionsList
                    ?.singleOrNull { it.actionType == ActionType.Cast }
            passUntil(maxPasses = 6) { discoveredCast() != null }.shouldBeTrue()
            submitAction(discoveredCast()!!)
            allMessages.last { it.hasSelectTargetsReq() }.allowCancel shouldBe AllowCancel.Abort

            cancelAction()
            passUntil(maxPasses = 10) { game().stack.isEmpty }.shouldBeTrue()
            assertSoftly {
                human.hand.card("Counterspell")
                ai.life shouldBe 17
            }
        }
    })

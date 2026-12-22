package leyline.session.combat

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.testkit.SessionTest

class CommanderPodCombatTest :
    SessionTest({
        session(
            "split attacks preserve both defenders and continue after one leaves",
            puzzleFile = "data/puzzles/commander-pod-combat.pzl",
            fullControl = true,
        ) {
            advanceToCombat()
            val request = allMessages.last { it.hasDeclareAttackersReq() }.declareAttackersReq
            val targets = mapOf(human.battlefield.iid("Savannah Lions") to 3, human.battlefield.iid("Elite Vanguard") to 2)
            val recipients =
                targets.mapValues { (id, seat) ->
                    request.attackersList
                        .first { it.attackerInstanceId == id }
                        .legalDamageRecipientsList
                        .single { it.playerSystemSeatId == seat }
                }
            val echo =
                toggleAttackers(recipients.keys.toList(), damageRecipients = recipients)
                    .last { it.hasDeclareAttackersReq() }
                    .declareAttackersReq
            echo.attackersList
                .filter { it.hasSelectedDamageRecipient() }
                .associate { it.attackerInstanceId to it.selectedDamageRecipient.playerSystemSeatId } shouldBe targets
            submitAttackers()
            val third = checkNotNull(bridge.getPlayer(SeatId(3)))
            passUntil(maxPasses = 30) { third.hasLost() } shouldBe true
            assertSoftly {
                bridge.getPlayer(SeatId(2))?.life shouldBe 2
                bridge.getPlayer(SeatId(4))?.life shouldBe 3
                game().isGameOver shouldBe false
            }
        }
    })

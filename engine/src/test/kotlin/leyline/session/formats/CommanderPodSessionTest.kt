package leyline.session.formats

import forge.game.player.GameLossReason
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.types.SeatId
import leyline.copilot.CopilotProposalService
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beOnBattlefieldOf
import leyline.testkit.declareAttackersResp
import leyline.testkit.playerDamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.DamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.DeclareAttackersReq
import wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate

private fun podCombatBoard(state: String) =
    """
    [metadata]
    Name:Pod combat
    Players:4
    Goal:Win
    Turns:3
    HideGoal:true

    [state]
    HumanLife=20
    AILife=20
    p2life=20
    p3life=20
    humanlibrary=Forest;Forest;Forest
    ailibrary=Forest;Forest;Forest
    p2library=Forest;Forest;Forest
    p3library=Forest;Forest;Forest
    """.trimIndent() + "\n" + state.trimIndent()

class CommanderPodSessionTest :
    SessionTest({
        session(
            "split attacks preserve both defenders and continue after one leaves",
            puzzleFile = "data/puzzles/commander-pod-combat.pzl",
            fullControl = true,
        ) {
            advanceToCombat()
            val commits =
                allMessages
                    .map { it.gameStateMessage }
                    .filter { it.update == GameStateUpdate.SendAndRecord && it.timersCount > 0 }
            commits.shouldNotBeEmpty()
            commits.forEach { state -> state.timersList.map { it.timerId } shouldBe listOf(1, 2, 3, 4) }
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
        session(
            "each encore token must attack its own opponent and says so until it does",
            puzzle =
                podCombatBoard(
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    humangraveyard=Impulsive Pilferer
                    humanbattlefield=Mountain;Mountain;Mountain;Mountain;Grizzly Bears
                    p3battlefield=Blazing Archon
                    """,
                ),
            fullControl = true,
        ) {
            activateAbilityFromGraveyard("Impulsive Pilferer") shouldBe true
            passUntilResolved()
            passUntil { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
            val initial = allMessages.last { it.hasDeclareAttackersReq() }.declareAttackersReq
            val bears = human.battlefield.iid("Grizzly Bears")
            val required =
                initial.attackersList.filter { it.mustAttack }.associate { row ->
                    row.attackerInstanceId to row.legalDamageRecipientsList.map { it.playerSystemSeatId }
                }
            val (atSecond, atThird) =
                listOf(2, 3).map { seat -> required.entries.single { it.value == listOf(seat) }.key }

            fun declare(vararg targets: Pair<Int, Int>): DeclareAttackersReq {
                val recipients = targets.associate { (attacker, seat) -> attacker to playerDamageRecipient(seat) }
                return toggleAttackers(recipients.keys.toList(), damageRecipients = recipients)
                    .last { it.hasDeclareAttackersReq() }
                    .declareAttackersReq
            }
            val sameDefender = declare(atSecond to 3, atThird to 3, bears to 3)
            val met = declare(atSecond to 2)
            assertSoftly {
                initial.attackWarningsList.map { it.instanceId } shouldContainExactlyInAnyOrder listOf(atSecond, atThird)
                initial.qualifiedAttackersList
                    .single { it.attackerInstanceId == atSecond }
                    .legalDamageRecipientsList
                    .map { it.playerSystemSeatId } shouldBe listOf(2, 3)
                sameDefender.canSubmitAttackers shouldBe false
                sameDefender.attackWarningsList.map { it.instanceId } shouldBe listOf(atSecond)
                sameDefender.attackersList
                    .single { it.attackerInstanceId == atSecond }
                    .selectedDamageRecipient.playerSystemSeatId shouldBe 3
                met.attackWarningsList shouldBe emptyList()
                met.canSubmitAttackers shouldBe true
            }
        }
        session(
            "three encore tokens accept only the one spread that sends each to its own opponent",
            puzzle =
                podCombatBoard(
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    humangraveyard=Impulsive Pilferer
                    humanbattlefield=Mountain;Mountain;Mountain;Mountain
                    """,
                ),
            fullControl = true,
        ) {
            activateAbilityFromGraveyard("Impulsive Pilferer") shouldBe true
            passUntilResolved()
            passUntil { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
            val rows = allMessages.last { it.hasDeclareAttackersReq() }.declareAttackersReq.attackersList
            val targets = rows.associate { it.attackerInstanceId to it.legalDamageRecipientsList.single() }

            fun declare(recipients: Map<Int, DamageRecipient>) =
                toggleAttackers(recipients.keys.toList(), damageRecipients = recipients)
                    .last { it.hasDeclareAttackersReq() }
                    .declareAttackersReq
            val rotated = declare(targets.keys.zip(targets.values.drop(1) + targets.values.first()).toMap())
            val spread = declare(targets)
            assertSoftly {
                targets.values.map { it.playerSystemSeatId } shouldContainExactlyInAnyOrder listOf(2, 3, 4)
                rotated.canSubmitAttackers shouldBe false
                rotated.attackWarningsList.map { it.instanceId } shouldContainExactlyInAnyOrder targets.keys
                spread.attackWarningsList shouldBe emptyList()
                spread.canSubmitAttackers shouldBe true
            }
        }
        session(
            "a goaded creature must attack someone other than the player who goaded it",
            puzzle =
                podCombatBoard(
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    humanbattlefield=Grizzly Bears;Savannah Lions
                    """,
                ),
            fullControl = true,
        ) {
            human.battlefield.card("Grizzly Bears").addGoad(game().nextTimestamp, ai)
            advanceToCombat()
            val bears = human.battlefield.iid("Grizzly Bears")
            val initial = allMessages.last { it.hasDeclareAttackersReq() }.declareAttackersReq
            val met =
                toggleAttackers(listOf(bears), damageRecipients = mapOf(bears to playerDamageRecipient(4)))
                    .last { it.hasDeclareAttackersReq() }
                    .declareAttackersReq
            assertSoftly {
                val row = initial.attackersList.single { it.mustAttack }
                row.attackerInstanceId shouldBe bears
                row.legalDamageRecipientsList.map { it.playerSystemSeatId } shouldBe listOf(3, 4)
                initial.attackWarningsList.map { it.instanceId } shouldBe listOf(bears)
                initial.canSubmitAttackers shouldBe false
                met.attackWarningsList shouldBe emptyList()
                met.canSubmitAttackers shouldBe true
            }
        }
        session(
            "a goaded creature is not marked when another attack is as good under an attacker maximum",
            puzzle =
                podCombatBoard(
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    humanbattlefield=Grizzly Bears;Savannah Lions
                    aibattlefield=Silent Arbiter;Trove of Temptation
                    """,
                ),
            fullControl = true,
        ) {
            human.battlefield.card("Grizzly Bears").addGoad(game().nextTimestamp, ai)
            advanceToCombat()
            val initial = allMessages.last { it.hasDeclareAttackersReq() }.declareAttackersReq

            fun alone(
                name: String,
                seat: Int,
            ) = human.battlefield.iid(name).let { attacker ->
                toggleAttackers(listOf(attacker), damageRecipients = mapOf(attacker to playerDamageRecipient(seat)))
                    .last { it.hasDeclareAttackersReq() }
                    .declareAttackersReq
                    .also { deselectAttackers(listOf(attacker)) }
            }
            val bears = alone("Grizzly Bears", 3)
            val lions = alone("Savannah Lions", 2)
            assertSoftly {
                listOf(initial, bears, lions).forEach { request ->
                    request.attackersList.none { it.mustAttack } shouldBe true
                    request.attackWarningsList shouldBe emptyList()
                }
                bears.canSubmitAttackers shouldBe true
                lions.canSubmitAttackers shouldBe true
            }
        }
        session(
            "attack all without a named defender goes at the only one offered",
            puzzle =
                podCombatBoard(
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    humanbattlefield=Grizzly Bears
                    aibattlefield=Blazing Archon
                    p2battlefield=Blazing Archon
                    p3battlefield=Liliana of the Veil|Counters:LOYALTY=3
                    """,
                ),
            fullControl = true,
        ) {
            passUntil { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
            val start = messageSnapshot()
            send(submitWithGsId(declareAttackersResp(autoDeclare = true)))
            drainSink()
            val echo = messagesSince(start).last { it.hasDeclareAttackersReq() }.declareAttackersReq
            echo.attackersList.map { it.selectedDamageRecipient.playerSystemSeatId } shouldBe listOf(4)
            submitAttackers()
            passUntil(maxPasses = 10) { checkNotNull(bridge.getPlayer(SeatId(4))).life == 18 } shouldBe true
        }
        session(
            "attack all without a named defender is refused when several are offered",
            puzzle =
                podCombatBoard(
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    humanbattlefield=Grizzly Bears
                    """,
                ),
            fullControl = true,
        ) {
            passUntil { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
            send(submitWithGsId(declareAttackersResp(autoDeclare = true)))
            submitAttackers()
            passUntil(maxPasses = 30) { turn() > 1 }
            (2..4).map { checkNotNull(bridge.getPlayer(SeatId(it))).life } shouldBe listOf(20, 20, 20)
        }
        session(
            "attack all without a named defender is refused when an attacker may not attack the only player offered",
            puzzle =
                podCombatBoard(
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    humanbattlefield=Wind Drake;Grizzly Bears
                    aibattlefield=Blazing Archon
                    p2battlefield=Blazing Archon
                    p3battlefield=Form of the Dragon;Liliana of the Veil|Counters:LOYALTY=3
                    """,
                ),
            fullControl = true,
        ) {
            passUntil { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
            val offered =
                allMessages.last { it.hasDeclareAttackersReq() }.declareAttackersReq.attackersList.map { row ->
                    row.legalDamageRecipientsList.map { it.playerSystemSeatId }.filter { it != 0 }
                }
            offered shouldContainExactlyInAnyOrder listOf(listOf(4), emptyList())
            val start = messageSnapshot()
            send(submitWithGsId(declareAttackersResp(autoDeclare = true)))
            drainSink()
            messagesSince(start)
                .filter { it.hasDeclareAttackersReq() }
                .flatMap { it.declareAttackersReq.attackersList }
                .none { it.hasSelectedDamageRecipient() } shouldBe true
        }
        session(
            "a human blocker is offered only the attacker coming at their planeswalker",
            puzzle =
                podCombatBoard(
                    """
                    ActivePlayer=p2
                    ActivePhase=COMBAT_DECLARE_ATTACKERS
                    humanbattlefield=Jace Beleren|Id:501|Counters:LOYALTY=3;Wall of Wood
                    aibattlefield=Liliana of the Veil|Id:502|Counters:LOYALTY=3
                    p2battlefield=Craw Wurm|Attacking:501|Tapped;Colossal Dreadmaw|Attacking:502|Tapped
                    """,
                ),
            fullControl = true,
        ) {
            val third = checkNotNull(bridge.getPlayer(SeatId(3)))
            val wurm = third.battlefield.iid("Craw Wurm")
            val wall = human.battlefield.iid("Wall of Wood")
            passUntil { allMessages.any { it.hasDeclareBlockersReq() } } shouldBe true
            val blocker =
                allMessages
                    .last { it.hasDeclareBlockersReq() }
                    .declareBlockersReq.blockersList
                    .single()
            blocker.blockerInstanceId shouldBe wall
            blocker.attackerInstanceIdsList shouldBe listOf(wurm)
            declareBlockers(mapOf(wall to wurm))
            passThroughCombat()
            assertSoftly {
                "Wall of Wood" should beInGraveyardOf(human)
                "Jace Beleren" should beOnBattlefieldOf(human)
                "Liliana of the Veil" should beInGraveyardOf(ai)
            }
        }

        session(
            "damage from two commanders is counted apart for the same player",
            puzzle =
                podCombatBoard(
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    humanbattlefield=Ghalta, Primal Hunger|IsCommander;Kozilek, the Great Distortion|IsCommander
                    """,
                ).replace("p2life=20", "p2life=60").replace("p3life=20", "p3life=60"),
            fullControl = true,
        ) {
            val (ghalta, kozilek) = listOf("Ghalta, Primal Hunger", "Kozilek, the Great Distortion").map { human.battlefield.card(it) }
            val third = checkNotNull(bridge.getPlayer(SeatId(3)))
            val fourth = checkNotNull(bridge.getPlayer(SeatId(4)))
            // Ghalta's next 12 make 21 for seat 3. Seat 4 also reaches 21, but from two commanders.
            third.addCommanderDamage(ghalta, 9)
            fourth.addCommanderDamage(ghalta, 9)
            advanceToCombat()
            val targets = mapOf(human.battlefield.iid(ghalta.name) to 3, human.battlefield.iid(kozilek.name) to 4)
            val offered = allMessages.last { it.hasDeclareAttackersReq() }.declareAttackersReq.attackersList
            val recipients =
                targets.mapValues { (id, seat) ->
                    offered.single { it.attackerInstanceId == id }.legalDamageRecipientsList.single { it.playerSystemSeatId == seat }
                }
            declareAttackers(targets.keys.toList(), recipients)
            passUntil(maxPasses = 30) { third.hasLost() } shouldBe true
            assertSoftly {
                third.outcome.lossState shouldBe GameLossReason.CommanderDamage
                third.life shouldBe 48
                fourth.life shouldBe 48
                fourth.getCommanderDamage(ghalta) shouldBe 9
                fourth.getCommanderDamage(kozilek) shouldBe 12
                fourth.hasLost() shouldBe false
                game().isGameOver shouldBe false
            }
        }

        session(
            "advice makes a required block against a lethal commander when another opponent is the first defender",
            puzzle =
                podCombatBoard(
                    """
                    ActivePlayer=p2
                    ActivePhase=COMBAT_DECLARE_ATTACKERS
                    humanbattlefield=Grizzly Bears
                    p2battlefield=Isamaru, Hound of Konda|Id:501|IsCommander|Tapped;Lure|AttachedTo:501
                    """,
                ),
            fullControl = true,
        ) {
            val commander = checkNotNull(bridge.getPlayer(SeatId(3))).battlefield.card("Isamaru, Hound of Konda")
            val bears = human.battlefield.iid("Grizzly Bears")
            // A position cannot name the attacked player at a table of four. The commander's next 2 make 21.
            game().combat.addAttacker(commander, human)
            human.addCommanderDamage(commander, 19)
            passUntil { allMessages.any { it.hasDeclareBlockersReq() } } shouldBe true
            val combat = game().combat
            combat.getDefenderPlayerByAttacker(commander) shouldBe human
            combat.defenders.first() shouldNotBe human
            val request = allMessages.last { it.hasDeclareBlockersReq() }
            val block = CopilotProposalService(bridge, SeatId(1)).propose(request).blocks.single()
            block.blocker.instanceId to block.attacker.instanceId shouldBe (bears to bridge.instanceId(commander))
            declareBlockers(mapOf(bears to bridge.instanceId(commander)))
            passThroughCombat()
            assertSoftly {
                human.hasLost() shouldBe false
                human.getCommanderDamage(commander) shouldBe 19
                "Grizzly Bears" should beInGraveyardOf(human)
            }
        }

        for (attackPlaneswalker in listOf(false, true)) {
            val target = if (attackPlaneswalker) "their planeswalker" else "the player"
            session(
                "trample addressed through seat three deals excess damage to $target",
                puzzle =
                    podCombatBoard(
                        """
                        ActivePlayer=Human
                        ActivePhase=Main1
                        humanbattlefield=Charging Monstrosaur|Id:501;Lure|AttachedTo:501
                        p2battlefield=Grizzly Bears;Liliana of the Veil|Counters:LOYALTY=3
                        """,
                    ),
                fullControl = true,
            ) {
                val third = checkNotNull(bridge.getPlayer(SeatId(3)))
                val trampler = human.battlefield.iid("Charging Monstrosaur")
                val bears = third.battlefield.iid("Grizzly Bears")
                val liliana = third.battlefield.iid("Liliana of the Veil")
                advanceToCombat()
                val request = allMessages.last { it.hasDeclareAttackersReq() }.declareAttackersReq
                val offered = request.attackersList.single().legalDamageRecipientsList
                val recipient =
                    if (attackPlaneswalker) {
                        offered.single { it.planeswalkerInstanceId == liliana }
                    } else {
                        offered.single { it.playerSystemSeatId == 3 }
                    }
                declareAttackers(listOf(trampler), mapOf(trampler to recipient))
                passUntil { allMessages.any { it.hasAssignDamageReq() } } shouldBe true
                val assigner =
                    allMessages
                        .last { it.hasAssignDamageReq() }
                        .assignDamageReq.damageAssignersList
                        .single()
                val assignment = assigner.assignmentsList.map { it.instanceId to it.assignedDamage }
                assignment shouldBe listOf(bears to 2, 3 to 3)
                assignDamage(listOf(trampler to assignment))
                passThroughCombat()
                assertSoftly {
                    "Grizzly Bears" should beInGraveyardOf(third)
                    "Liliana of the Veil" should if (attackPlaneswalker) beInGraveyardOf(third) else beOnBattlefieldOf(third)
                    third.life shouldBe if (attackPlaneswalker) 20 else 17
                    ai.life shouldBe 20
                }
            }
        }
        session(
            "eliminating a middle seat leaves the surviving seats available as targets",
            puzzleFile = "data/puzzles/commander-pod-combat.pzl",
            fullControl = true,
        ) {
            val third = checkNotNull(bridge.getPlayer(SeatId(3)))
            val fourth = checkNotNull(bridge.getPlayer(SeatId(4)))
            assertSoftly {
                third.life shouldBe 2
                fourth.life shouldBe 3
            }
            castSpellByName("Shock") shouldBe true
            selectTargets(listOf(3))
            passUntilResolved()
            assertSoftly {
                third.hasLost() shouldBe true
                game().isGameOver shouldBe false
                bridge.cutCoordinator.committedGameOverOutcome() shouldBe null
            }

            castSpellByName("Lightning Bolt") shouldBe true
            selectTargets(listOf(4))
            passUntilResolved()
            fourth.hasLost() shouldBe true
            bridge.getPlayer(SeatId(2))?.life shouldBe 4
        }
        session(
            "eliminating the human ends the solo session with no invented table winner",
            puzzle =
                """
                [metadata]
                Name:Human elimination
                Players:4
                Goal:Win
                Turns:3
                HideGoal:true

                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=2
                AILife=40
                p2life=40
                p3life=40
                humanhand=Shock
                humanbattlefield=Mountain
                humanlibrary=Mountain
                ailibrary=${List(40) { "Island" }.joinToString(";")}
                p2library=${List(40) { "Forest" }.joinToString(";")}
                p3library=${List(40) { "Plains" }.joinToString(";")}
                """.trimIndent(),
            fullControl = true,
        ) {
            val loop = checkNotNull(bridge.gameLoopControllerForTest())
            val game = game()
            val turnAtLoss = game.phaseHandler.turn
            castSpellByName("Shock") shouldBe true
            selectTargets(listOf(1))
            passUntilResolved()
            val result = allMessages.last { it.hasIntermissionReq() }.intermissionReq.result
            result.result shouldBe wotc.mtgo.gre.external.messaging.Messages.ResultType.WinLoss
            result.winningTeamId shouldBe 0
            loop.getEngineThread()?.join(2_000)
            assertSoftly {
                loop.isRunning shouldBe false
                game.phaseHandler.turn shouldBe turnAtLoss
                allMessages.dropWhile { !it.hasIntermissionReq() }.drop(1).any { it.hasGameStateMessage() } shouldBe false
            }
        }
    })

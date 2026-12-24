package leyline.session.combat

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.copilot.CopilotProposalService
import leyline.copilot.SuppliedDecision
import leyline.testkit.MatchFlowHarness
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.tooling.headless.HeadlessResponseMode
import wotc.mtgo.gre.external.messaging.Messages.AttackWarningType
import wotc.mtgo.gre.external.messaging.Messages.DamageRecType
import wotc.mtgo.gre.external.messaging.Messages.DamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.DeclareAttackersReq

/**
 * Attack restrictions and requirements reach the declaration prompt, and a declaration
 * Forge rejects leaves no attackers behind, so the next declaration is judged alone.
 */
class AttackConstraintDeclarationTest :
    SessionTest({

        fun MatchFlowHarness.selectAttackers(instanceIds: List<Int>): DeclareAttackersReq =
            after { toggleAttackers(instanceIds) }.expectOneDeclareAttackersReq()

        /** Submits the current selection and returns the request Forge re-opens after rejecting it. */
        fun MatchFlowHarness.submitRejectedAttack(): DeclareAttackersReq {
            val reopened = after { submitAttackers() }.expectOneDeclareAttackersReq()
            assertSoftly {
                phase() shouldBe "COMBAT_DECLARE_ATTACKERS"
                game()
                    .combat
                    ?.attackers
                    .orEmpty()
                    .shouldBeEmpty()
                reopened.attackersList.none { it.hasSelectedDamageRecipient() }.shouldBeTrue()
            }
            return reopened
        }

        fun MatchFlowHarness.finishCombat(): Boolean = passUntil(maxPasses = 10) { phase() == "MAIN2" || isGameOver() }

        session(
            "a global attacker maximum blocks submitting two attackers and accepts one after a rejected submit",
            fullControl = true,
            responseMode = HeadlessResponseMode.PolicyVisible,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Silent Arbiter;Grizzly Bears;Savannah Lions
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            advanceToCombat()
            val bears = human.battlefield.iid("Grizzly Bears")
            val lions = human.battlefield.iid("Savannah Lions")
            val initial = allMessages.last { it.hasDeclareAttackersReq() }.declareAttackersReq
            assertSoftly {
                initial.hasRestrictions.shouldBeTrue()
                initial.canSubmitAttackers.shouldBeTrue()
            }

            val oneSelected = selectAttackers(listOf(bears))
            val twoSelected = selectAttackers(listOf(lions))
            val reopened = submitRejectedAttack()
            declareAttackers(listOf(bears))
            val settled = finishCombat()
            assertSoftly {
                oneSelected.canSubmitAttackers.shouldBeTrue()
                twoSelected.canSubmitAttackers.shouldBeFalse()
                reopened.hasRestrictions.shouldBeTrue()
                settled.shouldBeTrue()
                ai.life shouldBe 18
            }
        }

        session(
            "a creature that cannot attack alone blocks a solo submit and attacks with a partner after a rejected submit",
            fullControl = true,
            responseMode = HeadlessResponseMode.PolicyVisible,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Loyal Pegasus;Grizzly Bears
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            advanceToCombat()
            val pegasus = human.battlefield.iid("Loyal Pegasus")
            val bears = human.battlefield.iid("Grizzly Bears")

            val solo = selectAttackers(listOf(pegasus))
            val paired = selectAttackers(listOf(bears))
            val soloAgain = after { deselectAttackers(listOf(bears)) }.expectOneDeclareAttackersReq()
            submitRejectedAttack()
            declareAttackers(listOf(pegasus, bears))
            val settled = finishCombat()
            assertSoftly {
                solo.hasRestrictions.shouldBeTrue()
                solo.canSubmitAttackers.shouldBeFalse()
                paired.canSubmitAttackers.shouldBeTrue()
                soloAgain.canSubmitAttackers.shouldBeFalse()
                settled.shouldBeTrue()
                ai.life shouldBe 16
            }
        }

        session(
            "an unmet attack requirement blocks submit and accepts the required attacker after a rejected submit",
            fullControl = true,
            responseMode = HeadlessResponseMode.PolicyVisible,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Bloodrock Cyclops;Grizzly Bears
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            advanceToCombat()
            val cyclops = human.battlefield.iid("Bloodrock Cyclops")
            val bears = human.battlefield.iid("Grizzly Bears")
            val initial = allMessages.last { it.hasDeclareAttackersReq() }.declareAttackersReq
            val withoutRequired = selectAttackers(listOf(bears))
            val reopened = submitRejectedAttack()
            declareAttackers(listOf(cyclops))
            val settled = finishCombat()
            assertSoftly {
                initial.hasRequirements.shouldBeTrue()
                initial.canSubmitAttackers.shouldBeFalse()
                withoutRequired.canSubmitAttackers.shouldBeFalse()
                reopened.hasRequirements.shouldBeTrue()
                settled.shouldBeTrue()
                ai.life shouldBe 17
            }
        }

        session(
            "a creature that must attack is marked on its row and named in a warning",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Bloodrock Cyclops;Grizzly Bears
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            advanceToCombat()
            val cyclops = human.battlefield.iid("Bloodrock Cyclops")
            val initial = allMessages.last { it.hasDeclareAttackersReq() }.declareAttackersReq

            val withOther = selectAttackers(listOf(human.battlefield.iid("Grizzly Bears")))
            val met = selectAttackers(listOf(cyclops))
            assertSoftly {
                listOf(initial, withOther, met).forEach { request ->
                    request.attackersList.filter { it.mustAttack }.map { it.attackerInstanceId } shouldBe listOf(cyclops)
                }
                initial.attackWarningsList.map { it.instanceId } shouldBe listOf(cyclops)
                initial.attackWarningsList.map { it.type } shouldBe listOf(AttackWarningType.MustAttack)
                withOther.attackWarningsList.map { it.instanceId } shouldBe listOf(cyclops)
                met.attackWarningsList.shouldBeEmpty()
                met.canSubmitAttackers.shouldBeTrue()
            }
        }

        session(
            "a creature that would have to pay to attack is not marked as required",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Bloodrock Cyclops;Plains;Plains
                aibattlefield=Ghostly Prison
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            advanceToCombat()
            val initial = allMessages.last { it.hasDeclareAttackersReq() }.declareAttackersReq
            assertSoftly {
                initial.attackersList.map { it.mustAttack } shouldBe listOf(false)
                initial.attackWarningsList.shouldBeEmpty()
                initial.canSubmitAttackers.shouldBeTrue()
            }
        }

        session(
            "neither of two creatures that must attack is marked when only one may",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Silent Arbiter;Bloodrock Cyclops;Bloodrock Cyclops
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            advanceToCombat()
            val cyclopes =
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { it.name == "Bloodrock Cyclops" }
                    .map { bridge.instanceId(it) }
            val prompt = allMessages.last { it.hasDeclareAttackersReq() }
            val initial = prompt.declareAttackersReq
            val service = CopilotProposalService(bridge, SeatId(1))
            assertSoftly {
                initial.attackersList.none { it.mustAttack }.shouldBeTrue()
                initial.attackWarningsList.shouldBeEmpty()
                initial.canSubmitAttackers.shouldBeFalse()
                cyclopes.forEach {
                    service.realize(prompt, SuppliedDecision("attack", targets = listOf(it))).targets.map { ref -> ref.instanceId } shouldBe
                        listOf(it)
                }
            }

            cyclopes.forEach { cyclops ->
                val alone = selectAttackers(listOf(cyclops))
                assertSoftly {
                    alone.attackersList.none { it.mustAttack }.shouldBeTrue()
                    alone.canSubmitAttackers.shouldBeTrue()
                    service
                        .realize(allMessages.last { it.hasDeclareAttackersReq() }, SuppliedDecision("attack", targets = listOf(cyclops)))
                        .intent shouldBe "submit_attackers"
                }
                after { deselectAttackers(listOf(cyclops)) }.expectOneDeclareAttackersReq()
            }
        }

        session(
            "a creature brought along by another attacker is marked until it attacks too",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Viashino Bey;Grizzly Bears
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            advanceToCombat()
            val bears = human.battlefield.iid("Grizzly Bears")
            val initial = allMessages.last { it.hasDeclareAttackersReq() }.declareAttackersReq
            val beyAlone = selectAttackers(listOf(human.battlefield.iid("Viashino Bey")))
            val both = selectAttackers(listOf(bears))
            assertSoftly {
                initial.attackersList.none { it.mustAttack }.shouldBeTrue()
                initial.attackWarningsList.shouldBeEmpty()
                initial.canSubmitAttackers.shouldBeTrue()
                beyAlone.attackersList.filter { it.mustAttack }.map { it.attackerInstanceId } shouldBe listOf(bears)
                beyAlone.attackWarningsList.map { it.instanceId } shouldBe listOf(bears)
                beyAlone.canSubmitAttackers.shouldBeFalse()
                both.attackWarningsList.shouldBeEmpty()
                both.canSubmitAttackers.shouldBeTrue()
            }
        }

        session(
            "a creature brought along is not marked when another can fill the attacker maximum",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Ekundu Cyclops;Grizzly Bears;Savannah Lions
                aibattlefield=Crawlspace
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            advanceToCombat()
            val bears = human.battlefield.iid("Grizzly Bears")
            val lions = human.battlefield.iid("Savannah Lions")
            val service = CopilotProposalService(bridge, SeatId(1))
            val attack = SuppliedDecision("attack", targets = listOf(bears, lions))
            val bearsAlone = selectAttackers(listOf(bears))
            val next = service.realize(allMessages.last { it.hasDeclareAttackersReq() }, attack)
            val both = selectAttackers(listOf(lions))
            assertSoftly {
                bearsAlone.attackersList.none { it.mustAttack }.shouldBeTrue()
                bearsAlone.attackWarningsList.shouldBeEmpty()
                bearsAlone.canSubmitAttackers.shouldBeFalse()
                next.targets.map { it.instanceId } shouldBe listOf(lions)
                both.canSubmitAttackers.shouldBeTrue()
                service.realize(allMessages.last { it.hasDeclareAttackersReq() }, attack).intent shouldBe "submit_attackers"
            }
        }

        session(
            "a creature brought along is marked when only it can fill the attacker maximum",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Ekundu Cyclops;Grizzly Bears
                aibattlefield=Crawlspace
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            advanceToCombat()
            val cyclops = human.battlefield.iid("Ekundu Cyclops")
            val bearsAlone = selectAttackers(listOf(human.battlefield.iid("Grizzly Bears")))
            assertSoftly {
                bearsAlone.attackersList.filter { it.mustAttack }.map { it.attackerInstanceId } shouldBe listOf(cyclops)
                bearsAlone.attackWarningsList.map { it.instanceId } shouldBe listOf(cyclops)
            }
        }

        session(
            "a creature brought along is marked when the other one can only attack alone",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Ekundu Cyclops;Grizzly Bears;Master of Cruelties
                aibattlefield=Crawlspace
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            advanceToCombat()
            val cyclops = human.battlefield.iid("Ekundu Cyclops")
            val bearsAlone = selectAttackers(listOf(human.battlefield.iid("Grizzly Bears")))
            assertSoftly {
                bearsAlone.attackersList.filter { it.mustAttack }.map { it.attackerInstanceId } shouldBe listOf(cyclops)
                bearsAlone.attackWarningsList.map { it.instanceId } shouldBe listOf(cyclops)
            }
        }

        session(
            "a creature goaded by the only opponent must attack them",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Grizzly Bears
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            human.battlefield.card("Grizzly Bears").addGoad(game().nextTimestamp, ai)
            advanceToCombat()
            val bears = human.battlefield.iid("Grizzly Bears")
            val initial = allMessages.last { it.hasDeclareAttackersReq() }.declareAttackersReq
            val met = selectAttackers(listOf(bears))
            assertSoftly {
                val row = initial.attackersList.single()
                row.mustAttack.shouldBeTrue()
                row.legalDamageRecipientsList.map { it.playerSystemSeatId } shouldBe listOf(2)
                initial.attackWarningsList.map { it.instanceId } shouldBe listOf(bears)
                met.attackWarningsList.shouldBeEmpty()
                met.canSubmitAttackers.shouldBeTrue()
            }
        }

        session(
            "a player choosing another player's attackers is held to that player's attacker maximum",
            puzzle = """
                ActivePlayer=AI
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Master Warcraft
                humanbattlefield=Mountain;Mountain;Mountain;Mountain
                humanlibrary=Forest;Forest;Forest
                aibattlefield=Silent Arbiter;Centaur Courser;Grizzly Bears
                ailibrary=Island;Island;Island
                """,
            turns = 4,
            aiScript = listOf(ScriptedAction.PassPriority),
        ) {
            val courser = ai.battlefield.iid("Centaur Courser")
            val bears = ai.battlefield.iid("Grizzly Bears")
            val atHuman =
                DamageRecipient
                    .newBuilder()
                    .setType(DamageRecType.Player_a0e5)
                    .setPlayerSystemSeatId(1)
                    .build()
            castSpellByName("Master Warcraft").shouldBeTrue()
            passUntil(maxPasses = 20) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()

            val one =
                after {
                    toggleAttackers(
                        listOf(courser),
                        damageRecipients = mapOf(courser to atHuman),
                    )
                }.expectOneDeclareAttackersReq()
            val two = after { toggleAttackers(listOf(bears), damageRecipients = mapOf(bears to atHuman)) }.expectOneDeclareAttackersReq()
            val reopened = submitRejectedAttack()
            toggleAttackers(listOf(courser), damageRecipients = mapOf(courser to atHuman))
            submitAttackers()
            passUntil(maxPasses = 40) { human.life == 17 }
            assertSoftly {
                one.hasRestrictions.shouldBeTrue()
                one.canSubmitAttackers.shouldBeTrue()
                two.canSubmitAttackers.shouldBeFalse()
                reopened.hasRestrictions.shouldBeTrue()
                human.life shouldBe 17
            }
        }
    })

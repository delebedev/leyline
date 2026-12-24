package leyline.session.combat

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.BlockWarningType
import wotc.mtgo.gre.external.messaging.Messages.DeclareBlockersReq

/** A block the rules require, asked for on the request and followed through each change. */
class BlockRequirementDeclarationTest :
    SessionTest({
        fun board(
            blockers: String,
            attackers: String,
        ) = """
            ActivePlayer=AI
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=$blockers
            humanlibrary=Forest;Forest;Forest;Forest;Forest
            aibattlefield=$attackers
            ailibrary=Island;Island;Island;Island;Island
            """.trimIndent()

        val attack = listOf(ScriptedAction.Attack(listOf("Colossal Dreadmaw", "Craw Wurm")), ScriptedAction.PassPriority)

        fun MatchFlowHarness.request(): DeclareBlockersReq = allMessages.last { it.hasDeclareBlockersReq() }.declareBlockersReq

        fun DeclareBlockersReq.warned() = blockWarningsList.map { it.instanceId to it.type }

        session(
            "a lure is named until every creature able to block the attacker does",
            puzzle = board("Grizzly Bears;Savannah Lions", "Colossal Dreadmaw|Id:1;Craw Wurm;Lure|AttachedTo:1"),
            aiScript = attack,
        ) {
            passUntil(maxPasses = 40) { allMessages.any { it.hasDeclareBlockersReq() } }.shouldBeTrue()
            val dreadmaw = ai.battlefield.iid("Colossal Dreadmaw")
            val bears = human.battlefield.iid("Grizzly Bears")
            val lions = human.battlefield.iid("Savannah Lions")

            val first = request()
            toggleBlockers(mapOf(bears to dreadmaw))
            val one = request()
            toggleBlockers(mapOf(lions to dreadmaw))
            val both = request()
            submitBlockers()

            assertSoftly {
                first.warned() shouldContainExactlyInAnyOrder
                    listOf(
                        dreadmaw to BlockWarningType.MustBeBlockedByAll,
                        bears to BlockWarningType.MustBlock,
                        lions to BlockWarningType.MustBlock,
                    )
                one.warned() shouldContainExactlyInAnyOrder
                    listOf(dreadmaw to BlockWarningType.MustBeBlockedByAll, lions to BlockWarningType.MustBlock)
                both.warned().shouldBeEmpty()
                both.blockersList.all { it.mustBlock }.shouldBeTrue()
                // Craw Wurm deals 6 and Colossal Dreadmaw tramples 3 past its two blockers.
                human.life shouldBe 11
            }
        }
    })

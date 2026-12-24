package leyline.copilot

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.UnitTag
import leyline.testkit.playerDamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.Attacker
import wotc.mtgo.gre.external.messaging.Messages.BlockWarning
import wotc.mtgo.gre.external.messaging.Messages.BlockWarningType
import wotc.mtgo.gre.external.messaging.Messages.Blocker
import wotc.mtgo.gre.external.messaging.Messages.DamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.DeclareAttackersReq
import wotc.mtgo.gre.external.messaging.Messages.DeclareBlockersReq

/**
 * Pins the stateless declaration walk: the committed set is read off the
 * (re-)prompt, and each step declares one missing desired attacker until none
 * is missing — then Submit.
 */
@Suppress("MissingAssertSoftly")
class CombatDeclarationDiffTest :
    FunSpec({

        tags(UnitTag)

        fun attacker(
            iid: Int,
            committed: Boolean,
        ): Attacker =
            Attacker
                .newBuilder()
                .setAttackerInstanceId(iid)
                .apply { if (committed) setSelectedDamageRecipient(DamageRecipient.newBuilder().setPlayerSystemSeatId(2)) }
                .build()

        fun blocker(
            iid: Int,
            blocking: Int? = null,
        ): Blocker =
            Blocker
                .newBuilder()
                .setBlockerInstanceId(iid)
                .apply { if (blocking != null) addSelectedAttackerInstanceIds(blocking) else addAttackerInstanceIds(999) }
                .build()

        test("committed attackers are the entries carrying selectedDamageRecipient") {
            val req =
                DeclareAttackersReq
                    .newBuilder()
                    .addAttackers(attacker(263, committed = true))
                    .addAttackers(attacker(264, committed = false))
                    .build()
            CombatDeclarationDiff.committedAttackers(req) shouldBe setOf(263)
        }

        test("committed blocks are the entries carrying selectedAttackerInstanceIds") {
            val req =
                DeclareBlockersReq
                    .newBuilder()
                    .addBlockers(blocker(10, blocking = 20))
                    .addBlockers(blocker(11))
                    .build()
            CombatDeclarationDiff.committedBlocks(req) shouldBe mapOf(10 to 20)
        }

        test("attacker step declares one missing desired attacker at a time") {
            val step = CombatDeclarationDiff.attackerStep(committed = setOf(263), desired = setOf(263, 264))
            step.shouldBeInstanceOf<SimDecision.DeclareAttackers>().attackerInstanceIds shouldBe listOf(264)
        }

        test("attacker step submits an accepted attacker the AI no longer desires instead of declaring it again") {
            CombatDeclarationDiff.attackerStep(committed = setOf(263, 264), desired = setOf(263)) shouldBe SimDecision.SubmitAttackers
        }

        test("attacker step submits when committed equals desired") {
            CombatDeclarationDiff.attackerStep(committed = setOf(263), desired = setOf(263)) shouldBe SimDecision.SubmitAttackers
        }

        test("attacker step submits immediately when no attack is desired and nothing committed") {
            CombatDeclarationDiff.attackerStep(committed = emptySet(), desired = emptySet()) shouldBe SimDecision.SubmitAttackers
        }

        test("attacker selection ignores unqualified desires and converges through qualified declarations") {
            val req =
                DeclareAttackersReq
                    .newBuilder()
                    .addQualifiedAttackers(attacker(294, committed = false))
                    .addQualifiedAttackers(attacker(311, committed = false))
                    .build()
            val desired = CombatDeclarationDiff.qualifiedDesiredAttackers(req, linkedSetOf(325, 294, 311))

            CombatDeclarationDiff
                .attackerStep(committed = emptySet(), desired = desired)
                .shouldBeInstanceOf<SimDecision.DeclareAttackers>()
                .attackerInstanceIds shouldBe listOf(294)
            CombatDeclarationDiff
                .attackerStep(committed = setOf(294), desired = desired)
                .shouldBeInstanceOf<SimDecision.DeclareAttackers>()
                .attackerInstanceIds shouldBe listOf(311)
            CombatDeclarationDiff.attackerStep(committed = setOf(294, 311), desired = desired) shouldBe
                SimDecision.SubmitAttackers
        }

        test("attacker selection submits no attackers when every desire is unqualified") {
            val req =
                DeclareAttackersReq
                    .newBuilder()
                    .addQualifiedAttackers(attacker(294, committed = false))
                    .build()
            val desired = CombatDeclarationDiff.qualifiedDesiredAttackers(req, linkedSetOf(325))

            CombatDeclarationDiff.attackerStep(committed = emptySet(), desired = desired) shouldBe SimDecision.SubmitAttackers
        }

        test("attacker plan declares a creature that must attack first even when the AI leaves it out") {
            val req =
                DeclareAttackersReq
                    .newBuilder()
                    .addAttackers(attacker(510, committed = false).toBuilder().setMustAttack(true))
                    .addQualifiedAttackers(attacker(511, committed = false))
                    .addQualifiedAttackers(attacker(510, committed = false))
                    .build()

            CombatDeclarationDiff.plannedAttackers(req, emptySet()) shouldBe setOf(510)
            val desired = CombatDeclarationDiff.plannedAttackers(req, linkedSetOf(511))
            CombatDeclarationDiff
                .attackerStep(committed = emptySet(), desired = desired)
                .shouldBeInstanceOf<SimDecision.DeclareAttackers>()
                .attackerInstanceIds shouldBe listOf(510)
            CombatDeclarationDiff
                .attackerStep(committed = setOf(510), desired = desired)
                .shouldBeInstanceOf<SimDecision.DeclareAttackers>()
                .attackerInstanceIds shouldBe listOf(511)
        }

        test("a creature that must attack is offered only the recipients that meet its requirement") {
            fun row(
                iid: Int,
                vararg seats: Int,
            ) = attacker(iid, committed = false).toBuilder().addAllLegalDamageRecipients(seats.map(::playerDamageRecipient))
            val req =
                DeclareAttackersReq
                    .newBuilder()
                    .addAttackers(row(510, 3).setMustAttack(true))
                    .addAttackers(row(511, 2, 3))
                    .addQualifiedAttackers(row(510, 2, 3))
                    .addQualifiedAttackers(row(511, 2, 3))
                    .build()

            req.offeredRecipients(510) shouldBe listOf(playerDamageRecipient(3))
            req.offeredRecipients(511) shouldBe listOf(playerDamageRecipient(2), playerDamageRecipient(3))
        }

        test("attacker plan keeps a committed creature that must attack") {
            val req =
                DeclareAttackersReq
                    .newBuilder()
                    .addAttackers(attacker(511, committed = false))
                    .addAttackers(attacker(510, committed = true).toBuilder().setMustAttack(true))
                    .addQualifiedAttackers(attacker(511, committed = false))
                    .addQualifiedAttackers(attacker(510, committed = false))
                    .build()

            val desired = CombatDeclarationDiff.plannedAttackers(req, emptySet())
            CombatDeclarationDiff.attackerStep(CombatDeclarationDiff.committedAttackers(req), desired) shouldBe
                SimDecision.SubmitAttackers
        }

        test("blocker step assigns the complete desired declaration in one response") {
            val assign = CombatDeclarationDiff.blockerStep(committed = emptyMap(), desired = mapOf(10 to 20, 11 to 21))
            assign.shouldBeInstanceOf<SimDecision.DeclareBlockers>().assignments shouldBe mapOf(10 to 20, 11 to 21)
        }

        test("blocker step submits an accepted declaration instead of reconsidering its target") {
            val step = CombatDeclarationDiff.blockerStep(committed = mapOf(10 to 20), desired = mapOf(10 to 21))

            step shouldBe SimDecision.SubmitBlockers
        }

        test("blocker step submits an accepted partial declaration when a fresh consult changes its mind") {
            val step = CombatDeclarationDiff.blockerStep(committed = mapOf(10 to 20), desired = emptyMap())
            step shouldBe SimDecision.SubmitBlockers
        }

        test("blocker step submits when committed equals desired — including the no-blocks case") {
            CombatDeclarationDiff.blockerStep(committed = mapOf(10 to 20), desired = mapOf(10 to 20)) shouldBe
                SimDecision.SubmitBlockers
            CombatDeclarationDiff.blockerStep(committed = emptyMap(), desired = emptyMap()) shouldBe SimDecision.SubmitBlockers
        }

        fun mustBlock(
            iid: Int,
            vararg attackers: Int,
        ): Blocker =
            Blocker
                .newBuilder()
                .setBlockerInstanceId(iid)
                .setMustBlock(true)
                .addAllAttackerInstanceIds(attackers.toList())
                .build()

        val mustBeBlocked =
            BlockWarning
                .newBuilder()
                .setInstanceId(21)
                .setType(BlockWarningType.MustBeBlocked)
                .build()

        test("required blocks block the attacker the prompt warns must be blocked unless the plan names another offered one") {
            val req =
                DeclareBlockersReq
                    .newBuilder()
                    .addBlockers(mustBlock(10, 20, 21))
                    .addBlockers(blocker(11))
                    .addBlockers(blocker(12, blocking = 21).toBuilder().setMustBlock(true))
                    .addBlockWarnings(mustBeBlocked)
                    .build()

            CombatDeclarationDiff.requiredBlocks(req) shouldBe mapOf(10 to 21)
            CombatDeclarationDiff.requiredBlocks(req, mapOf(10 to 20)) shouldBe mapOf(10 to 20)
            CombatDeclarationDiff.requiredBlocks(req, mapOf(10 to 99)) shouldBe mapOf(10 to 21)
            CombatDeclarationDiff.committedRequiredBlockers(req) shouldBe setOf(12)
        }

        test("required blocks send every creature a lure binds at the lured attacker") {
            val req =
                DeclareBlockersReq
                    .newBuilder()
                    .addBlockers(mustBlock(10, 20, 21))
                    .addBlockers(mustBlock(11, 20, 21))
                    .addBlockWarnings(mustBeBlocked.toBuilder().setType(BlockWarningType.MustBeBlockedByAll))
                    .addBlockWarnings(BlockWarning.newBuilder().setInstanceId(10).setType(BlockWarningType.MustBlock))
                    .addBlockWarnings(BlockWarning.newBuilder().setInstanceId(11).setType(BlockWarningType.MustBlock))
                    .build()

            CombatDeclarationDiff.requiredBlocks(req) shouldBe mapOf(10 to 21, 11 to 21)
            CombatDeclarationDiff.warnsOfRefusal(req) shouldBe true
        }

        test("every block warning holds back a submit, also one without a type") {
            fun warning(type: BlockWarningType) = BlockWarning.newBuilder().setInstanceId(10).setType(type)

            fun request(vararg types: BlockWarningType) =
                DeclareBlockersReq
                    .newBuilder()
                    .apply { types.forEach { addBlockWarnings(warning(it)) } }
                    .build()

            CombatDeclarationDiff.warnsOfRefusal(request()) shouldBe false
            CombatDeclarationDiff.warnsOfRefusal(request(BlockWarningType.CannotBlockAlone)) shouldBe true
            CombatDeclarationDiff.warnsOfRefusal(request(BlockWarningType.InsufficientBlockers)) shouldBe true
            CombatDeclarationDiff.warnsOfRefusal(request(BlockWarningType.None_a071)) shouldBe true
        }

        test("required blocks leave the row with one warned attacker its only choice") {
            val warned = { iid: Int ->
                BlockWarning
                    .newBuilder()
                    .setInstanceId(iid)
                    .setType(BlockWarningType.MustBeBlocked)
                    .build()
            }
            val req =
                DeclareBlockersReq
                    .newBuilder()
                    .addBlockers(mustBlock(10, 20, 21))
                    .addBlockers(mustBlock(11, 20))
                    .addBlockWarnings(warned(20))
                    .addBlockWarnings(warned(21))
                    .build()

            CombatDeclarationDiff.requiredBlocks(req) shouldBe mapOf(11 to 20, 10 to 21)
            CombatDeclarationDiff.requiredBlocks(req).keys.first() shouldBe 11
        }

        test("planned blocks add a block on an attacker the prompt warns must be blocked when the plan leaves it unblocked") {
            val req =
                DeclareBlockersReq
                    .newBuilder()
                    .addBlockers(mustBlock(10, 20, 21))
                    .addBlockers(mustBlock(11, 21))
                    .addBlockWarnings(mustBeBlocked)
                    .build()

            CombatDeclarationDiff.plannedBlocks(req, mapOf(10 to 20)) shouldBe mapOf(10 to 20, 11 to 21)
            CombatDeclarationDiff.plannedBlocks(req, mapOf(10 to 21)) shouldBe mapOf(10 to 21)
        }

        test("blocker step declares a required block when the plan has none, one at a time, then submits") {
            CombatDeclarationDiff
                .blockerStep(committed = emptyMap(), desired = emptyMap(), required = linkedMapOf(10 to 21, 11 to 21))
                .shouldBeInstanceOf<SimDecision.DeclareBlockers>()
                .assignments shouldBe mapOf(10 to 21)
            CombatDeclarationDiff
                .blockerStep(committed = mapOf(10 to 21), desired = emptyMap(), required = mapOf(11 to 21))
                .shouldBeInstanceOf<SimDecision.DeclareBlockers>()
                .assignments shouldBe mapOf(11 to 21)
            CombatDeclarationDiff.blockerStep(committed = mapOf(10 to 21), desired = emptyMap(), required = emptyMap()) shouldBe
                SimDecision.SubmitBlockers
        }

        test("blocker step sends the plan first and adds a block still required on its echo") {
            CombatDeclarationDiff
                .blockerStep(committed = emptyMap(), desired = mapOf(11 to 20), required = mapOf(10 to 21))
                .shouldBeInstanceOf<SimDecision.DeclareBlockers>()
                .assignments shouldBe mapOf(11 to 20)
            CombatDeclarationDiff
                .blockerStep(committed = mapOf(11 to 20), desired = mapOf(11 to 20), required = mapOf(10 to 21))
                .shouldBeInstanceOf<SimDecision.DeclareBlockers>()
                .assignments shouldBe mapOf(10 to 21)
        }

        test("blocker selection keeps only blocker-specific offered or selected attackers") {
            val req =
                DeclareBlockersReq
                    .newBuilder()
                    .addBlockers(
                        Blocker
                            .newBuilder()
                            .setBlockerInstanceId(10)
                            .addAttackerInstanceIds(20)
                            .addAttackerInstanceIds(21),
                    ).addBlockers(blocker(11, blocking = 22))
                    .build()

            CombatDeclarationDiff.qualifiedDesiredBlocks(
                req,
                linkedMapOf(10 to 21, 11 to 22, 12 to 20),
            ) shouldBe mapOf(10 to 21, 11 to 22)
            CombatDeclarationDiff.qualifiedDesiredBlocks(req, mapOf(10 to 99, 11 to 20)) shouldBe emptyMap()
        }
    })

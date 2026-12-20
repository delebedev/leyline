package leyline.session.combat

import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import leyline.game.bundle.InvariantCheck
import leyline.game.bundle.InvariantSelection
import leyline.testkit.SessionTest
import leyline.testkit.TestCardInjector
import leyline.testkit.clientMessage
import leyline.tooling.headless.MatchFlowHarness
import leyline.tooling.headless.planeswalkerDamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.DeclareAttackersResp
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

/**
 * protocol: DamageDealt.single-recipient — damage to a planeswalker names the planeswalker instance.
 * protocol: DamageDealt.combat-type — combat damage to a planeswalker carries `type` 1.
 * protocol: DamageDealt.noncombat-type — spell damage to a planeswalker carries `type` 2.
 * protocol: DamageDealt.spell-source — spell damage to a planeswalker names the spell's stack instance.
 * protocol: DamageDealt.counter-loss-source — the loyalty or defense CounterRemoved that follows names the damage source.
 *
 * Damage to a planeswalker removes loyalty counters (CR 120.3c). The loyalty `CounterRemoved` follows the
 * `DamageDealt` row and names the same source.
 */
class PlaneswalkerDamageTest :
    SessionTest({
        val validation =
            InvariantSelection.protocolFactsExcept(
                "combat playback can skip queued gsIds in some lanes",
                InvariantCheck.GsIdMonotonicity,
            )

        session(
            "combat damage to a planeswalker publishes one DamageDealt per attacker before the loyalty loss",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Mountain
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Mountain;Mountain;Mountain
                """,
            turns = 5,
            validation = validation,
        ) {
            val attackers =
                List(2) {
                    TestCardInjector.inject(bridge, HUMAN_SEAT, "Raging Goblin", ZoneType.Battlefield, sick = false).instanceId
                }
            val planeswalker = TestCardInjector.inject(bridge, OPPONENT_SEAT, "Liliana of the Veil", ZoneType.Battlefield)
            planeswalker.card.setCounters(CounterEnumType.LOYALTY, 3)
            val startTurn = turn()

            attackPlaneswalker(planeswalker.instanceId)
            passThroughCombat(startTurn)

            val gsm = damageGsm(planeswalker.instanceId)
            val damage = gsm.rows(AnnotationType.DamageDealt_af5a).filter { planeswalker.instanceId in it.affectedIdsList }
            val loyalty = gsm.rows(AnnotationType.CounterRemoved).filter { planeswalker.instanceId in it.affectedIdsList }
            assertSoftly {
                damage.map { it.affectorId } shouldContainExactlyInAnyOrder attackers
                damage.forEach { row ->
                    row.affectedIdsList shouldContainExactly listOf(planeswalker.instanceId)
                    row.int("damage") shouldBe 1
                    row.int("type") shouldBe 1
                }
                loyalty.map { it.affectorId } shouldContainExactlyInAnyOrder attackers
                loyalty.forEach { row -> row.int("transaction_amount") shouldBe 1 }
                gsm.annotationsList.indexOf(damage.first()) shouldBeLessThan gsm.annotationsList.indexOf(loyalty.first())
            }
        }

        session(
            "spell damage to a planeswalker names the spell and carries the noncombat type",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Shock
                humanbattlefield=Mountain
                aibattlefield=Liliana of the Veil|Counters:LOYALTY=3
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            val planeswalker = ai.battlefield.iid("Liliana of the Veil")
            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(planeswalker))
            passUntilResolved(maxPasses = 10)

            val gsm = damageGsm(planeswalker)
            val shock = gsm.rows(AnnotationType.ResolutionStart).single().affectorId
            val damage = gsm.rows(AnnotationType.DamageDealt_af5a).single()
            val loyalty = gsm.rows(AnnotationType.CounterRemoved).single { planeswalker in it.affectedIdsList }
            assertSoftly {
                damage.affectorId shouldBe shock
                damage.affectedIdsList shouldContainExactly listOf(planeswalker)
                damage.int("damage") shouldBe 2
                damage.int("type") shouldBe 2
                loyalty.affectorId shouldBe shock
                gsm.annotationsList.indexOf(damage) shouldBeLessThan gsm.annotationsList.indexOf(loyalty)
            }
        }

        session(
            "lethal combat damage removes the loyalty from the planeswalker before it leaves the battlefield",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Mountain
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Mountain;Mountain;Mountain
                """,
            turns = 5,
            validation = validation,
        ) {
            val attackers =
                List(2) {
                    TestCardInjector.inject(bridge, HUMAN_SEAT, "Raging Goblin", ZoneType.Battlefield, sick = false).instanceId
                }
            val planeswalker = TestCardInjector.inject(bridge, OPPONENT_SEAT, "Liliana of the Veil", ZoneType.Battlefield)
            planeswalker.card.setCounters(CounterEnumType.LOYALTY, 2)
            val startTurn = turn()

            attackPlaneswalker(planeswalker.instanceId)
            passThroughCombat(startTurn)

            val gsm = damageGsm(planeswalker.instanceId)
            val damage = gsm.rows(AnnotationType.DamageDealt_af5a).filter { planeswalker.instanceId in it.affectedIdsList }
            val loyalty = gsm.rows(AnnotationType.CounterRemoved)
            val idChange = gsm.rows(AnnotationType.ObjectIdChanged).single { planeswalker.instanceId in it.affectedIdsList }
            assertSoftly {
                damage.map { it.affectorId } shouldContainExactlyInAnyOrder attackers
                loyalty.map { it.affectorId } shouldContainExactlyInAnyOrder attackers
                loyalty.forEach { row ->
                    row.affectedIdsList shouldContainExactly listOf(planeswalker.instanceId)
                    gsm.annotationsList.indexOf(row) shouldBeLessThan gsm.annotationsList.indexOf(idChange)
                }
            }
        }

        session(
            "spell damage to a battle names the spell and precedes the defense loss",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Shock
                humanbattlefield=Mountain;Invasion of Zendikar|Counters:DEFENSE=3
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            human.battlefield.card("Invasion of Zendikar").protectingPlayer = ai
            val battle = human.battlefield.iid("Invasion of Zendikar")
            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(battle))
            passUntilResolved(maxPasses = 10)

            val gsm = damageGsm(battle)
            val shock = gsm.rows(AnnotationType.ResolutionStart).single().affectorId
            val damage = gsm.rows(AnnotationType.DamageDealt_af5a).single()
            val defense = gsm.rows(AnnotationType.CounterRemoved).single { battle in it.affectedIdsList }
            assertSoftly {
                damage.affectorId shouldBe shock
                damage.affectedIdsList shouldContainExactly listOf(battle)
                damage.int("type") shouldBe 2
                defense.affectorId shouldBe shock
                defense.int("transaction_amount") shouldBe 2
                gsm.annotationsList.indexOf(damage) shouldBeLessThan gsm.annotationsList.indexOf(defense)
            }
        }
    })

private fun GameStateMessage.rows(type: AnnotationType): List<AnnotationInfo> = annotationsList.filter { type in it.typeList }

private fun AnnotationInfo.int(key: String): Int = detailsList.first { it.key == key }.valueInt32List.single()

private fun MatchFlowHarness.damageGsm(permanent: Int): GameStateMessage =
    withClue("no GSM removes counters from the damaged permanent") {
        allMessages
            .filter { it.hasGameStateMessage() }
            .map { it.gameStateMessage }
            .first { gsm ->
                gsm.rows(AnnotationType.CounterRemoved).any { permanent in it.affectedIdsList }
            }
    }

/** Auto-declares every attacker at [planeswalker] and submits the attack. */
private fun MatchFlowHarness.attackPlaneswalker(planeswalker: Int) {
    passUntil(maxPasses = 5) { allMessages.any { it.hasDeclareAttackersReq() } }
    send(
        submitWithGsId(
            clientMessage(ClientMessageType.DeclareAttackersResp_097b) {
                setDeclareAttackersResp(
                    DeclareAttackersResp
                        .newBuilder()
                        .setAutoDeclare(true)
                        .setAutoDeclareDamageRecipient(planeswalkerDamageRecipient(planeswalker)),
                )
            },
        ),
    )
    allMessages.addAll(sink.messages)
    allRawMessages.addAll(sink.rawMessages)
    accumulator.processAll(sink.messages)
    sink.clear()
    submitAttackers()
}

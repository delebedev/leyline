package leyline.session.costs

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.SessionTest.Companion.HUMAN_SEAT
import leyline.testkit.after
import leyline.testkit.annotationsOfType
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/** Damage dealt by a land while its mana pays for a spell. */
class PainLandPaymentTest :
    SessionTest({
        // protocol: ModifiedLife.affector
        session(
            "Caves of Koilos paying for a spell deals one damage and reports one loss",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Savannah Lions
                humanbattlefield=Caves of Koilos
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val cavesIid = human.battlefield.iid("Caves of Koilos")
            val messages =
                after {
                    castSpellByName("Savannah Lions").shouldBeTrue()
                    passUntilResolved()
                }.messages
            val loss = messages.annotationsOfType(AnnotationType.ModifiedLife).single()
            assertSoftly {
                messages.annotationsOfType(AnnotationType.DamageDealt_af5a).map { it.affectorId } shouldBe listOf(cavesIid)
                messages.annotationsOfType(AnnotationType.SyntheticEvent).map { it.affectorId } shouldBe listOf(cavesIid)
                loss.affectorId shouldBe cavesIid
                loss.affectedIdsList shouldBe listOf(HUMAN_SEAT)
                loss.detailInt("life") shouldBe -1
                human.life shouldBe 19
            }
        }
    })

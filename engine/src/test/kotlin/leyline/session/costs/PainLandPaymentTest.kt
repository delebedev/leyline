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
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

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

        // protocol: ModifiedLife.affector
        session(
            "damage that costs the monarch no life leaves Mana Confluence its own payment",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=White Knight
                humanbattlefield=Archon of Coronation;Mana Confluence;Caves of Koilos
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            game().action.becomeMonarch(human, null)
            val cavesIid = human.battlefield.iid("Caves of Koilos")
            val confluence = human.battlefield.iid("Mana Confluence")
            val messages =
                after {
                    castSpellByName("White Knight").shouldBeTrue()
                    passUntilResolved()
                }.messages
            val loss = messages.annotationsOfType(AnnotationType.ModifiedLife).single()
            val confluenceAbility =
                messages.annotationsOfType(AnnotationType.AbilityInstanceCreated).single { it.affectorId == confluence }
            assertSoftly {
                loss.detailInt("life") shouldBe -1
                messages.annotationsOfType(AnnotationType.DamageDealt_af5a).map { it.affectorId } shouldBe listOf(cavesIid)
                loss.affectorId shouldBe confluenceAbility.affectedIdsList.single()
                human.life shouldBe 19
            }
        }

        // protocol: ModifiedLife.affector
        session(
            "damage that costs the monarch no life leaves Phyrexian mana its own payment",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Dismember
                humanbattlefield=Archon of Coronation;Caves of Koilos;Plains
                humanlibrary=Plains;Plains;Plains
                aibattlefield=Grizzly Bears
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            game().action.becomeMonarch(human, null)
            val cavesIid = human.battlefield.iid("Caves of Koilos")
            val messages =
                after {
                    val asked = after { castSpellByName("Dismember").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
                    val rows = asked.castingTimeOptionReqList.map { it.ctoId }
                    respondToManaTypeChoices(listOf(rows[0] to ManaColor.Phyrexian_afc9, rows[1] to ManaColor.Black_afc9))
                    selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
                    passUntilResolved()
                }.messages
            val loss = messages.annotationsOfType(AnnotationType.ModifiedLife).single()
            val start = messages.annotationsOfType(AnnotationType.ResolutionStart).single()
            assertSoftly {
                messages.annotationsOfType(AnnotationType.DamageDealt_af5a).map { it.affectorId } shouldBe listOf(cavesIid)
                loss.detailInt("life") shouldBe -2
                loss.affectorId shouldBe start.affectorId
                human.life shouldBe 18
            }
        }
    })

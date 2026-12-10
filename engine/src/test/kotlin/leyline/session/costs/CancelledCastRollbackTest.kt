package leyline.session.costs

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.FailureReason
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import forge.game.zone.ZoneType as ForgeZoneType

/**
 * A targeted cast whose mana payment fails after its targets are submitted is rolled back. The update
 * after the rejection must return the card to hand under an id the client is sent, and must not
 * announce the ended stack instance or the payment's undone taps.
 */
class CancelledCastRollbackTest :
    SessionTest({
        session(
            "a cast whose payment fails after targets are submitted returns the card to hand",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Dismember
                humanbattlefield=Swamp;Swamp
                humanlibrary=Swamp;Swamp
                aibattlefield=Grizzly Bears
                ailibrary=Forest;Forest
                """.trimIndent(),
        ) {
            val cto = after { castSpellByName("Dismember").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            // The first unpayable answer is asked again; the same answer again goes on to payment.
            val again =
                after { respondToManaTypeChoices(cto.castingTimeOptionReqList.map { it.ctoId to ManaColor.Black_afc9 }) }
                    .expectOneCastingTimeOptionsReq()
            respondToManaTypeChoices(again.castingTimeOptionReqList.map { it.ctoId to ManaColor.Black_afc9 })
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            drainSink()

            assertRolledBackToHand("Dismember")
        }

        session(
            "an unsure targeted spell whose payment fails returns the card to hand",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Shock
                humanbattlefield=Exotic Orchard
                humanlibrary=Plains;Plains
                aibattlefield=Grizzly Bears
                ailibrary=Mountain;Mountain
                """.trimIndent(),
        ) {
            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            drainSink()

            assertRolledBackToHand("Shock")
        }
    })

/**
 * The cast was rejected as unpayable, the card is back in hand under an id the client was sent, and no
 * message after the rejection names an instance id that the same message deletes.
 */
private fun MatchFlowHarness.assertRolledBackToHand(cardName: String) {
    val rejection = allMessages.indexOfLast { it.type == GREMessageType.IllegalRequest }
    val after = allMessages.drop(rejection + 1).filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
    val handId = human.hand.iid(cardName)
    assertSoftly {
        game().stack.isEmpty shouldBe true
        allMessages[rejection].illegalRequestMessage.reason shouldBe FailureReason.UnpayableCost
        after.flatMap { gsm -> gsm.gameObjectsList.map { it.instanceId } } shouldContain handId
        after.flatMap { gsm -> gsm.zonesList.filter { it.type.name.startsWith("Hand") }.flatMap { it.objectInstanceIdsList } } shouldContain
            handId
        after
            .flatMap { gsm ->
                gsm.annotationsList
                    .filter { AnnotationType.ObjectIdChanged !in it.typeList }
                    .flatMap { it.affectedIdsList }
                    .filter { it in gsm.diffDeletedInstanceIdsList }
            }.shouldBeEmpty()
        human
            .getCardsIn(ForgeZoneType.Battlefield)
            .filter { it.isTapped }
            .map { it.name }
            .shouldBeEmpty()
        after.flatMap { it.annotationsList }.filter { AnnotationType.TappedUntappedPermanent in it.typeList }.shouldBeEmpty()
    }
}

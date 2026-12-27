package leyline.copilot

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType

/** Each selection and the final submission must answer the latest target request. */
class ConsultTargetingFidelityTest :
    SessionTest({

        session(
            "consult-driven Giant Growth resolves via select-then-submit under fidelity mode",
            puzzleFile = "test-puzzles/pump-spell.pzl",
        ) {
            val creatureIid = humanBattlefieldCreatures().first().first
            castSpellByName("Giant Growth").shouldBeTrue()
            drainSink()
            allMessages.any { it.hasSelectTargetsReq() }.shouldBeTrue()

            for (expected in listOf(ClientMessageType.SelectTargetsResp_097b, ClientMessageType.SubmitTargetsReq)) {
                val prompt = allMessages.last { it.hasSelectTargetsReq() }
                val msg = consult("live", prompt).singleResponse()
                msg.type shouldBe expected
                msg.respId shouldBe prompt.msgId
                send(msg)
                drainSink()
            }

            passUntil(maxPasses = 6) { (cardByIid(creatureIid)?.netPower ?: 0) >= 4 }.shouldBeTrue()

            val creature = cardByIid(creatureIid).shouldNotBeNull()
            assertSoftly {
                creature.netPower shouldBeGreaterThanOrEqual 4
                "Giant Growth" should beInGraveyardOf(human)
                allMessages.count { it.type == GREMessageType.IllegalRequest } shouldBe 0
            }
        }
    })

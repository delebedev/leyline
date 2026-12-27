package leyline.session.costs

import forge.game.replacement.ReplacementHandler
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest

class OptionalLifePaymentTest :
    SessionTest({
        fun board(
            life: Int,
            battlefield: String = "",
            hand: String = "Temple Garden",
        ): String =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=$life
            AILife=20
            humanbattlefield=$battlefield
            humanhand=$hand
            humanlibrary=Plains;Plains;Plains;Plains
            ailibrary=Plains;Plains;Plains;Plains
            """.trimIndent()

        for ((life, restriction) in listOf(1 to "", 20 to "Platinum Emperion")) {
            session("an unaffordable life choice is not asked at $life life with '$restriction'", puzzle = board(life, restriction)) {
                val start = messageSnapshot()
                playLand("Temple Garden") shouldBe true
                assertSoftly {
                    messagesSince(start).count { it.hasOptionalActionMessage() } shouldBe 0
                    human.battlefield.card("Temple Garden").isTapped shouldBe true
                    human.life shouldBe life
                }
            }
        }

        session("the last two life can pay for an untapped land", puzzle = board(2, "Platinum Angel")) {
            holdNextOptionalAction()
            playLand("Temple Garden") shouldBe true
            allMessages.count { it.hasOptionalActionMessage() } shouldBe 1
            respondToOptionalAction(true)
            assertSoftly {
                human.life shouldBe 0
                human.battlefield.card("Temple Garden").isTapped shouldBe false
            }
        }

        session("a prevented payment stays unpaid even after accepting", puzzle = board(20, "Platinum Angel")) {
            val source = human.battlefield.card("Platinum Angel")
            source.addReplacementEffect(
                ReplacementHandler.parseReplacement(
                    "Event\$ PayLife | ActiveZones\$ Battlefield | ValidPlayer\$ You | Prevent\$ True",
                    source,
                    true,
                ),
            )
            holdNextOptionalAction()
            playLand("Temple Garden") shouldBe true
            allMessages.count { it.hasOptionalActionMessage() } shouldBe 1
            respondToOptionalAction(true)
            assertSoftly {
                human.life shouldBe 20
                human.battlefield.card("Temple Garden").isTapped shouldBe true
            }
        }

        session(
            "Forge can replace life payment with exiling cards and still pay",
            puzzle = board(20, "Ashiok, Wicked Manipulator|Counters:LOYALTY=5"),
        ) {
            holdNextOptionalAction()
            playLand("Temple Garden") shouldBe true
            allMessages.count { it.hasOptionalActionMessage() } shouldBe 1
            respondToOptionalAction(true)
            assertSoftly {
                human.life shouldBe 20
                human.battlefield.card("Temple Garden").isTapped shouldBe false
                human.getCardsIn(ZoneType.Exile).size shouldBe 2
            }
        }

        session(
            "unaffordable upkeep life payment applies the nonland consequence",
            puzzle = board(1, "Sangrophage", "Plains"),
            fullControl = true,
            turns = 4,
        ) {
            holdNextOptionalAction()
            passUntil(maxPasses = 30) {
                allMessages.any { it.hasOptionalActionMessage() } || (turn() == 3 && phase() == "MAIN1")
            } shouldBe true
            assertSoftly {
                allMessages.count { it.hasOptionalActionMessage() } shouldBe 0
                human.battlefield.card("Sangrophage").isTapped shouldBe true
                human.life shouldBe 1
            }
        }
    })

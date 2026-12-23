package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf

/**
 * Revealing Wind offers its caster any number of the face-down attackers and blockers, once,
 * and then finishes resolving.
 */
class RevealingWindTest :
    SessionTest({
        for (picked in listOf(0, 2)) {
            session(
                "Revealing Wind finishes after $picked face-down attackers are chosen",
                fullControl = true,
                forgeCatalog = true,
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=Revealing Wind
                    humanbattlefield=Grey Host Reinforcements|FaceDown;Plains|FaceDown;Forest;Forest;Forest
                    humanlibrary=Island;Island;Island
                    ailibrary=Forest;Forest;Forest;Forest
                    """.trimIndent(),
            ) {
                val attackers =
                    human
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .filter { it.isFaceDown }
                        .map { bridge.instanceId(it) }
                advanceToCombat()
                declareAttackers(attackers)
                castSpellByName("Revealing Wind") shouldBe true
                passUntil(maxPasses = 3) { allMessages.any { it.hasSelectNReq() } } shouldBe true

                val request = allMessages.last { it.hasSelectNReq() }.selectNReq
                assertSoftly {
                    request.minSel shouldBe 0
                    request.maxSel shouldBe 2
                    request.idsList shouldContainExactlyInAnyOrder attackers
                }
                respondToSelectN(request.idsList.take(picked))
                passUntil(maxPasses = 3) { game().stack.isEmpty } shouldBe true

                assertSoftly {
                    allMessages.count { it.hasSelectNReq() } shouldBe 1
                    "Revealing Wind" should beInGraveyardOf(human)
                }
            }
        }
    })

package leyline.behavior.cards

import forge.game.card.CardCollection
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

        // One look covers a face-down creature of each player, the human's first.
        for (aiLooks in listOf(true, false)) {
            val looker = if (aiLooks) "AI" else "person"
            session(
                "a look by the $looker at face-down creatures of both players records each under its owner",
                fullControl = true,
                forgeCatalog = true,
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Plains|FaceDown
                    humanlibrary=Island;Island;Island
                    aibattlefield=Grey Host Reinforcements|FaceDown
                    ailibrary=Forest;Forest;Forest;Forest
                    """.trimIndent(),
            ) {
                val mine = human.getZone(ZoneType.Battlefield).cards.single()
                val theirs = ai.getZone(ZoneType.Battlefield).cards.single()
                val theirGrpId = bridge.cardRepository.findGrpIdByName("Grey Host Reinforcements")!!
                val start = allMessages.size

                val controller = if (aiLooks) ai.controller else human.controller
                controller.reveal(CardCollection(listOf(mine, theirs)), ZoneType.Battlefield, human, null, false)
                passPriority()

                val shown =
                    allMessages
                        .drop(start)
                        .filter { it.hasGameStateMessage() }
                        .flatMap { it.gameStateMessage.gameObjectsList }
                        .filter { it.grpId == theirGrpId }
                // Only the person's own look tells them what the opposing card is.
                shown.map { it.ownerSeatId }.distinct() shouldBe if (aiLooks) emptyList() else listOf(2)
            }
        }
    })

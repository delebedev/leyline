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
 * Revealing Wind offers its caster the face-down attackers and blockers one at a time, each at most
 * once, and finishes resolving when they choose none or have looked at them all.
 */
class RevealingWindTest :
    SessionTest({
        for (picked in listOf(0, 1, 2)) {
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
                val looked = mutableListOf<Int>()
                val questions = (picked + 1).coerceAtMost(attackers.size)
                repeat(questions) { round ->
                    passUntil(maxPasses = 3) { allMessages.count { it.hasSelectNReq() } > round } shouldBe true

                    val request = allMessages.last { it.hasSelectNReq() }.selectNReq
                    assertSoftly {
                        request.minSel shouldBe 0
                        request.maxSel shouldBe 1
                        request.idsList shouldContainExactlyInAnyOrder attackers - looked.toSet()
                    }
                    val choice = if (round < picked) request.idsList.take(1) else emptyList()
                    looked += choice
                    respondToSelectN(choice)
                }
                passUntil(maxPasses = 3) { game().stack.isEmpty } shouldBe true

                assertSoftly {
                    allMessages.count { it.hasSelectNReq() } shouldBe questions
                    "Revealing Wind" should beInGraveyardOf(human)
                }
            }
        }

        // One look covers face-down creatures of both players, the human's first. The AI also
        // controls one the human owns, which only the AI may look at until the effect asks. The
        // looks happen while a spell that looks is resolving next.
        for (aiLooks in listOf(true, false)) {
            val looker = if (aiLooks) "AI" else "person"
            session(
                "a look by the $looker at face-down creatures of both players shows each card only to who may look",
                fullControl = true,
                forgeCatalog = true,
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=Revealing Wind
                    humanbattlefield=Plains|FaceDown;Forest;Forest;Forest
                    humanlibrary=Island;Island;Island
                    aibattlefield=Grey Host Reinforcements|FaceDown;Centaur Courser|Owner:Human|FaceDown:Manifested
                    ailibrary=Forest;Forest;Forest;Forest
                    """.trimIndent(),
            ) {
                val mine = human.getZone(ZoneType.Battlefield).cards.single { it.isFaceDown }
                val theirs = ai.getZone(ZoneType.Battlefield).cards
                val theirGrpIds =
                    listOf("Grey Host Reinforcements", "Centaur Courser").map { bridge.cardRepository.findGrpIdByName(it)!! }
                castSpellByName("Revealing Wind") shouldBe true
                val start = allMessages.size

                val controller = if (aiLooks) ai.controller else human.controller
                controller.reveal(CardCollection(listOf(mine) + theirs), ZoneType.Battlefield, human, null, false)
                passPriority()

                val shown =
                    allMessages
                        .drop(start)
                        .filter { it.hasGameStateMessage() }
                        .flatMap { it.gameStateMessage.gameObjectsList }
                        .map { it.grpId }
                        .filter { it in theirGrpIds }
                        .toSet()
                // Only the person's own look tells them what the AI's face-down creatures are.
                shown shouldBe if (aiLooks) emptySet() else theirGrpIds.toSet()
            }
        }

        // Forge shows a mandatory reveal to everyone but the card's owner, here the AI alone.
        session(
            "a mandatory reveal of a card the person owns and the AI controls reaches the person",
            fullControl = true,
            forgeCatalog = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanlibrary=Island;Island;Island
                aibattlefield=Lightning Bolt|Owner:Human|FaceDown:Manifested
                ailibrary=Forest;Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val stolen = ai.getZone(ZoneType.Battlefield).cards.single()
            val start = allMessages.size

            game().action.reveal(CardCollection(listOf(stolen)), human, true)
            passPriority()

            val boltGrpId = bridge.cardRepository.findGrpIdByName("Lightning Bolt")!!
            allMessages
                .drop(start)
                .filter { it.hasGameStateMessage() }
                .flatMap { it.gameStateMessage.gameObjectsList }
                .any { it.grpId == boltGrpId } shouldBe true
        }
    })

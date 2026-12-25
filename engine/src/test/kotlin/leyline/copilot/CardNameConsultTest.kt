package leyline.copilot

import forge.StaticData
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldStartWith
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ZoneType as WireZone

/**
 * A consult has no history, so its first card name must be one the effect accepts. Each answer is
 * delivered as the proposal encoded it, and the naming effect has to resolve from it.
 */
class CardNameConsultTest :
    SessionTest({
        val cursedScroll =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Cursed Scroll;Mountain;Mountain;Mountain
            humanhand=Hill Giant
            humanlibrary=Mountain;Mountain;Mountain
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()
        val alpineMoon =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Mountain
            humanhand=Alpine Moon
            humanlibrary=Mountain;Mountain;Mountain
            aibattlefield=Grizzly Bears
            ailibrary=Grizzly Bears;Mountain;Mountain
            """.trimIndent()

        fun MatchFlowHarness.namePrompt(): GREToClientMessage {
            passUntil(maxPasses = 4) { allMessages.any { it.hasStringInputReq() } } shouldBe true
            return allMessages.last { it.hasStringInputReq() }
        }

        for (source in listOf("live", "snapshot")) {
            session("Cursed Scroll resolves from the $source consult's name", puzzle = cursedScroll, fullControl = true) {
                activateAbility("Cursed Scroll") shouldBe true
                selectTargets(listOf(2))
                val prompt = namePrompt()
                val proposal = consult(source, prompt)
                assertSoftly(proposal) {
                    intent shouldBe "card_name"
                    // The only card in hand, so Forge AI's name always matches the reveal.
                    cardName shouldBe "Hill Giant"
                    reason shouldBe null
                    gameStateId shouldBe prompt.gameStateId
                    respId shouldBe prompt.msgId
                }
                deliver(proposal)
                passUntilResolved()
                assertSoftly {
                    allMessages.count { it.hasStringInputReq() } shouldBe 1
                    ai.life shouldBe 18
                }
            }

            session("Alpine Moon enters with the $source consult's nonbasic land", puzzle = alpineMoon, fullControl = true) {
                castSpellByName("Alpine Moon") shouldBe true
                val proposal = consult(source, namePrompt())
                assertSoftly(proposal) {
                    intent shouldBe "card_name"
                    // Forge AI starts from the opponent's nonland cards here, so the name is a fixed one and says so.
                    reason.shouldNotBeNull() shouldStartWith "unconsidered:"
                    val type =
                        StaticData
                            .instance()
                            .commonCards
                            .getCard(cardName)
                            .rules.type
                    type.isLand shouldBe true
                    type.isBasicLand shouldBe false
                }
                deliver(proposal)
                passUntilResolved()
                assertSoftly {
                    allMessages.count { it.hasStringInputReq() } shouldBe 1
                    human
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .single { it.name == "Alpine Moon" }
                        .namedCard shouldBe proposal.cardName
                }
            }
        }

        session("a prompt that reports a rejected name still gets one the effect accepts", puzzle = alpineMoon, fullControl = true) {
            castSpellByName("Alpine Moon") shouldBe true
            namePrompt()
            respondToCardName("Grizzly Bears")
            val prompt = allMessages.last { it.hasStringInputReq() }
            allMessages.count { it.hasStringInputReq() } shouldBe 2
            deliver(consult("live", prompt))
            passUntilResolved()
            assertSoftly {
                allMessages.count { it.hasStringInputReq() } shouldBe 2
                human.battlefield.card("Alpine Moon").namedCard shouldBe "Mutavault"
            }
        }

        session(
            "Conjurer's Ban on a rebuilt board does not take filler for a name to ban",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Swamp;Plains;Mountain
                humanhand=Conjurer's Ban
                humanlibrary=Swamp;Swamp;Swamp
                aihand=Hill Giant;Hill Giant
                ailibrary=Grizzly Bears;Grizzly Bears;Grizzly Bears
                """.trimIndent(),
            fullControl = true,
        ) {
            castSpellByName("Conjurer's Ban") shouldBe true
            val prompt = namePrompt()
            val rebuilt = consult("snapshot", prompt)
            assertSoftly {
                consult("live", prompt).cardName shouldBe "Grizzly Bears"
                // The rebuilt opponent library is unknown, and its filler shares a name with the Mountain in play.
                rebuilt.cardName shouldNotBe SnapshotLibrary.FILLER_CARD
                rebuilt.reason.shouldNotBeNull() shouldStartWith "unconsidered:"
            }
        }

        session(
            "Sorcerous Spyglass on a rebuilt board does not take filler in the opponent's hand for a card to name",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Plains;Plains
                humanhand=Sorcerous Spyglass
                humanlibrary=Plains;Plains;Plains
                aihand=Grizzly Bears;Grizzly Bears;Grizzly Bears
                aibattlefield=Prodigal Pyromancer
                ailibrary=Grizzly Bears;Grizzly Bears;Grizzly Bears
                """.trimIndent(),
            fullControl = true,
        ) {
            castSpellByName("Sorcerous Spyglass") shouldBe true
            val prompt = namePrompt()
            // Spyglass shows the hand; once the state hides it again, the rebuilt hand is filler, whose mana ability counts.
            val gsm = state()
            val hand = gsm.zonesList.single { it.type == WireZone.Hand && it.ownerSeatId == 2 }
            val hidden = gsm.gameObjectsList.filter { it.zoneId != hand.zoneId }
            val rebuilt =
                SnapshotConsult.consult(
                    gsm
                        .toBuilder()
                        .clearGameObjects()
                        .addAllGameObjects(hidden)
                        .build(),
                    prompt,
                    1,
                    bridge.cardRepository,
                )
            assertSoftly {
                hand.objectInstanceIdsCount shouldBe 3
                consult("live", prompt).cardName shouldBe "Prodigal Pyromancer"
                rebuilt.proposal.cardName shouldBe "Prodigal Pyromancer"
            }
        }
    })

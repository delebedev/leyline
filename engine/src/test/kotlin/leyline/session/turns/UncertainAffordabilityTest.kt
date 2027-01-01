package leyline.session.turns

import forge.game.phase.PhaseType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.annotationsOfType
import leyline.testkit.beInZoneOf
import leyline.testkit.beMissingFrom
import leyline.testkit.detailInt
import leyline.testkit.gameStateMessages
import leyline.testkit.performAction
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType

class UncertainAffordabilityTest :
    SessionTest({
        for ((relics, payable) in listOf(3 to true, 2 to false)) {
            session(
                "the second main phase stops for an artifact spell with $relics spare relics: $payable",
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20

                    humanhand=Mystic Forge;Ornithopter
                    humanbattlefield=Urza, Lord High Artificer|Tapped;${List(relics) { "Darksteel Relic" }.joinToString(";")}
                    humanlibrary=Island;Island;Island;Island
                    aibattlefield=Grizzly Bears
                    ailibrary=Forest;Forest;Forest;Forest
                    """.trimIndent(),
                turns = 3,
            ) {
                val firstTurn = turn()
                check(castSpellByName("Ornithopter"))
                check(passUntil(maxPasses = 12) { phase() == "MAIN2" || turn() > firstTurn })
                if (payable) {
                    assertSoftly {
                        turn() shouldBe firstTurn
                        phase() shouldBe "MAIN2"
                        offersCast("Mystic Forge") shouldBe true
                    }
                    check(resolveSpell("Mystic Forge"))
                    "Mystic Forge" should beInZoneOf(ZoneType.Battlefield, human)
                } else {
                    turn() shouldBe firstTurn + 1
                    "Mystic Forge" should beInZoneOf(ZoneType.Hand, human)
                }
            }
        }

        for ((board, payable) in listOf("Forest" to true, "" to false)) {
            session(
                "playing a filter keeps the turn only when it can fund a cast: $payable",
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=40
                    AILife=40

                    humanhand=Mossfire Valley;Hill Giant
                    humanbattlefield=$board
                    humancommand=Hardy Outlander|IsCommander;Karlach, Fury of Avernus|IsCommander
                    humanlibrary=Forest;Forest;Forest
                    ailibrary=Island;Island;Island
                    """.trimIndent(),
                turns = 3,
            ) {
                val firstTurn = turn()
                val hardy = human.getCardsIn(ZoneType.Command).single { it.name == "Hardy Outlander" }
                val iid = bridge.instanceId(hardy)
                val beforeLand = allMessages.size
                check(playLand("Mossfire Valley"))
                if (payable) {
                    assertSoftly {
                        turn() shouldBe firstTurn
                        phase() shouldBe "MAIN1"
                        allMessages
                            .last { it.hasActionsAvailableReq() }
                            .actionsAvailableReq.actionsList
                            .any { it.actionType == ActionType.Cast && it.instanceId == iid } shouldBe true
                    }
                    val lands = setOf(human.battlefield.iid("Forest"), human.battlefield.iid("Mossfire Valley"))
                    val beforeCast = allMessages.size
                    check(castSpellByName("Hardy Outlander", ZoneType.Command))
                    passUntilResolved()
                    val tapped =
                        allMessages
                            .drop(beforeCast)
                            .annotationsOfType(AnnotationType.TappedUntappedPermanent)
                            .filter { it.detailInt("tapped") == 1 }
                            .flatMap { it.affectedIdsList }
                            .toSet()
                    assertSoftly {
                        "Hardy Outlander" should beInZoneOf(ZoneType.Battlefield, human)
                        tapped shouldBe lands
                    }
                } else {
                    check(passUntil(maxPasses = 8) { turn() > firstTurn })
                    val firstTurnStates =
                        allMessages
                            .gameStateMessages()
                            .filter { it.turnInfo.turnNumber == firstTurn }
                            .map { it.gameStateId }
                            .toSet()
                    assertSoftly {
                        "Hardy Outlander" should beInZoneOf(ZoneType.Command, human)
                        allMessages
                            .drop(beforeLand)
                            .none { it.hasActionsAvailableReq() && it.gameStateId in firstTurnStates } shouldBe true
                    }
                }
            }
        }

        session(
            "Vivi keeps Divination playable on the first main phase without full control",
            puzzleFile = "data/puzzles/vivi-ornitier-once-per-turn.pzl",
        ) {
            // The two Islands alone cannot cast Divination. There is no other play to hold priority.
            game().phaseHandler.phase shouldBe PhaseType.MAIN1
            offersCast("Divination") shouldBe true
            val vivi = human.battlefield.card("Vivi Ornitier")
            check(resolveSpell("Divination"))
            assertSoftly {
                human.graveyard.card("Divination")
                human.getCardsIn(ZoneType.Hand).size shouldBe 2
                vivi.isTapped shouldBe false
                vivi.manaAbilities.single().activationsThisTurn shouldBe 1
                allMessages.none { it.type == GREMessageType.IllegalRequest } shouldBe true
            }
        }

        session(
            "a paid any-color filter keeps a white spell offered after automatic passing",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Dispatch;Ornithopter
                humanbattlefield=Giant's Boulder;Swamp
                humanlibrary=Plains;Plains;Plains
                aibattlefield=Grizzly Bears
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            turns = 3,
        ) {
            check(resolveSpell("Ornithopter"))
            assertSoftly {
                game().phaseHandler.phase shouldBe PhaseType.MAIN1
                game().phaseHandler.playerTurn shouldBe human
                offersCast("Dispatch") shouldBe true
            }
            check(castSpellByName("Dispatch"))
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            passUntilResolved()
            assertSoftly {
                human.graveyard.card("Dispatch")
                ai.battlefield.card("Grizzly Bears").isTapped shouldBe true
                human.battlefield.card("Giant's Boulder").isTapped shouldBe true
                allMessages.none { it.type == GREMessageType.IllegalRequest } shouldBe true
            }
        }

        session(
            "floating mana keeps a Convoke spell offered and castable",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Omni-Changeling;Air Elemental;Tormod's Crypt
                humanbattlefield=Island;Snow-Covered Island;Swamp;Mountain;Forest;Grizzly Bears
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            for (land in listOf("Island", "Snow-Covered Island", "Swamp", "Mountain", "Forest")) {
                activateMana(land) shouldBe true
            }
            human.manaPool.totalMana() shouldBe 5
            offersCast("Omni-Changeling") shouldBe true
            check(castSpellByName("Omni-Changeling"))
            passPayment()
            passUntilResolved()
            // Omni-Changeling enters as a copy of the untapped Grizzly Bears.
            assertSoftly {
                game().stack.isEmpty shouldBe true
                "Omni-Changeling" should beMissingFrom(ZoneType.Hand, human)
                "Grizzly Bears" should beInZoneOf(ZoneType.Battlefield, human, count = 2)
                human.manaPool.totalMana() shouldBe 0
            }
        }

        session(
            "an unresolved X keeps a Convoke spell offered and castable",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Chord of Calling
                humanbattlefield=Forest;Forest;Forest;Forest;Forest;Forest;Forest
                humanlibrary=Rumbling Baloth;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            turns = 3,
        ) {
            offersCast("Chord of Calling") shouldBe true
            holdNextNumericInput()
            check(castSpellByName("Chord of Calling"))
            respondToNumericInput(4)
            val search = allMessages.last { it.hasSearchReq() }.searchReq
            respondToSearch(listOf(search.itemsSoughtList.single()))
            passUntilResolved()
            assertSoftly {
                human.battlefield.card("Rumbling Baloth")
                human.graveyard.card("Chord of Calling")
            }
        }

        // North Star's effect: one spell may be paid as though its mana were of any type. Forge asks
        // about that optional conversion while probing affordability as well as while paying.
        val northStar =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Grizzly Bears
            humanbattlefield=North Star;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain
            humanlibrary=Mountain;Mountain;Mountain
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        session("an optional mana conversion keeps the spell offered without asking while probing", puzzle = northStar) {
            check(activateAbility("North Star"))
            passUntilResolved()

            assertSoftly {
                offersCast("Grizzly Bears") shouldBe true
                allMessages.none { it.hasOptionalActionMessage() } shouldBe true
            }
        }

        session("an optional mana conversion asks once when paying and pays when accepted", puzzle = northStar) {
            check(activateAbility("North Star"))
            passUntilResolved()
            check(resolveSpell("Grizzly Bears"))

            assertSoftly {
                allMessages.count { it.hasOptionalActionMessage() } shouldBe 1
                human.battlefield.card("Grizzly Bears")
            }
        }

        session("a declined optional mana conversion leaves the spell unpaid", puzzle = northStar) {
            check(activateAbility("North Star"))
            passUntilResolved()
            declineNextOptionalAction()
            check(castSpellByName("Grizzly Bears"))
            drainSink()

            assertSoftly {
                allMessages.count { it.hasOptionalActionMessage() } shouldBe 1
                human.hand.card("Grizzly Bears")
            }
        }
    })

private fun MatchFlowHarness.offersCast(cardName: String): Boolean {
    val iid = human.hand.iid(cardName)
    return allMessages
        .last { it.hasActionsAvailableReq() }
        .actionsAvailableReq
        .actionsList
        .any { it.actionType == ActionType.Cast && it.instanceId == iid }
}

/** Finish a Convoke payment without tapping creatures. */
private fun MatchFlowHarness.passPayment() {
    send(
        submitWithGsId(
            performAction { actionType = ActionType.Pass }
                .toBuilder()
                .setGameStateId(latestPromptGsId())
                .build(),
        ),
    )
    drainSink()
}

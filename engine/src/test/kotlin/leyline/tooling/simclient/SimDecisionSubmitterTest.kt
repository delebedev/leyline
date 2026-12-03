package leyline.tooling.simclient

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.copilot.DefaultDecisions
import leyline.testkit.SessionTest

/** Simclient submission of advisor decisions through the headless harness. */
class SimDecisionSubmitterTest :
    SessionTest({

        session(
            "a piles split submitted as group rows separates the piles and retires the request",
            puzzleFile = "data/puzzles/death-or-glory-self-separation.pzl",
        ) {
            val creatures = setOf("Grizzly Bears", "Savannah Lions", "Hill Giant")
            val req = castSpellUntilGroupReq("Death or Glory")
            val groupRequests = allMessages.count { it.hasGroupReq() }
            val names =
                req.instanceIdsList.associateWith { id ->
                    human
                        .getZone(ZoneType.Graveyard)
                        .cards
                        .single { bridge.instanceId(it) == id }
                        .name
                }
            val decision = DefaultDecisions.pileRows(req, req.instanceIdsList.take(1))

            SimDecisionSubmitter(this).submit(SimPromptResponseValue.Decision(decision)) shouldBe SimSubmitResult.Submitted
            passUntil { game().stackZone.isEmpty }.shouldBeTrue()

            val piles = decision.rows.map { row -> row.instanceIds.map(names::getValue).toSet() }
            val exiled =
                human
                    .getZone(ZoneType.Exile)
                    .cards
                    .map { it.name }
                    .filter { it in creatures }
                    .toSet()
            val returned =
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .map { it.name }
                    .filter { it in creatures }
                    .toSet()
            assertSoftly {
                allMessages.count { it.hasGroupReq() } shouldBe groupRequests
                listOf(piles[0] to piles[1], piles[1] to piles[0]).any { (gone, back) ->
                    gone == exiled && back == returned
                } shouldBe true
            }
        }
    })

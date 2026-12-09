package leyline.session.combat

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.allAnnotations
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/**
 * Blockers deal combat damage in the order they were declared, so lifelink's life gains and
 * wither's -1/-1 counters arrive in that order in every game. Each blocker blocks a different
 * attacker, and blockers of one kind have different powers, so the order shows in the amounts.
 * Several games in one process: a blocker order that followed identity hashes would differ
 * between them.
 */
class BlockerDamageOrderTest :
    SessionTest({
        for (game in 1..6) {
            session(
                "game $game: blockers' lifelink and wither amounts follow declaration order",
                puzzleFile = "test-puzzles/blocker-lifelink-wither-bands.pzl",
            ) {
                advanceToPhase("COMBAT_DECLARE_BLOCKERS")
                declareBlockers(
                    mapOf(
                        human.battlefield.iid("Child of Night") to ai.battlefield.iid("Craw Wurm"),
                        human.battlefield.iid("Vault Skirge") to ai.battlefield.iid("Siege Mastodon"),
                        human.battlefield.iid("Sickle Ripper") to ai.battlefield.iid("Centaur Courser"),
                        human.battlefield.iid("Boggart Ram-Gang") to ai.battlefield.iid("Kalonian Tusker"),
                    ),
                )
                passThroughCombat()

                val annotations = allMessages.allAnnotations()
                withClue("life gained: Child of Night (2), then Vault Skirge (1)") {
                    annotations.filter { AnnotationType.ModifiedLife in it.typeList }.map { it.detailInt("life") } shouldBe listOf(2, 1)
                }
                withClue("-1/-1 counters: Sickle Ripper (2), then Boggart Ram-Gang (3)") {
                    annotations
                        .filter { AnnotationType.CounterAdded in it.typeList }
                        .map { it.detailInt("transaction_amount") } shouldBe listOf(2, 3)
                }
            }
        }
    })

package leyline.session.combat

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.allAnnotations
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/**
 * Blockers deal combat damage in the order they were declared, so their damage, lifelink's life
 * gains and wither's -1/-1 counters arrive in that order in every game. Each blocker blocks a
 * different attacker, blockers of one kind have different powers, and each kind is declared
 * against battlefield and card-id order, so the order shows in the amounts. Several games in
 * one process: a blocker order that followed identity hashes would differ between them.
 */
class BlockerDamageOrderTest :
    SessionTest({
        for (game in 1..6) {
            session(
                "game $game: blockers' damage, lifelink and wither follow declaration order",
                puzzleFile = "test-puzzles/blocker-lifelink-wither-bands.pzl",
            ) {
                advanceToPhase("COMBAT_DECLARE_BLOCKERS")
                val blockers =
                    linkedMapOf(
                        human.battlefield.iid("Vault Skirge") to ai.battlefield.iid("Siege Mastodon"),
                        human.battlefield.iid("Child of Night") to ai.battlefield.iid("Craw Wurm"),
                        human.battlefield.iid("Boggart Ram-Gang") to ai.battlefield.iid("Kalonian Tusker"),
                        human.battlefield.iid("Sickle Ripper") to ai.battlefield.iid("Centaur Courser"),
                    )
                declareBlockers(blockers)
                passThroughCombat()

                val annotations = allMessages.allAnnotations()
                withClue("blockers' damage: Vault Skirge (1), Child of Night (2), Boggart Ram-Gang (3), Sickle Ripper (2)") {
                    annotations
                        .filter { AnnotationType.DamageDealt_af5a in it.typeList && it.affectorId in blockers.keys }
                        .map { it.detailInt("damage") } shouldBe listOf(1, 2, 3, 2)
                }
                withClue("life gained: Vault Skirge (1), then Child of Night (2)") {
                    val gains = annotations.filter { AnnotationType.ModifiedLife in it.typeList }
                    gains.map { it.detailInt("life") } shouldBe listOf(1, 2)
                    gains.map { it.affectorId } shouldBe blockers.keys.take(2)
                }
                withClue("-1/-1 counters: Boggart Ram-Gang (3), then Sickle Ripper (2)") {
                    annotations
                        .filter { AnnotationType.CounterAdded in it.typeList }
                        .map { it.detailInt("transaction_amount") } shouldBe listOf(3, 2)
                }
            }
        }
    })

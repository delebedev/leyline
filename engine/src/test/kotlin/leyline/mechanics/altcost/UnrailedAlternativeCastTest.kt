package leyline.mechanics.altcost

import forge.game.cost.Cost
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.bridge.PriorityActionCandidates
import leyline.bridge.getAllCastableAbilities
import leyline.bridge.handoff.PlayerAction
import leyline.game.mapping.ActionMapper
import leyline.game.snapshot.SnapshotCapture
import leyline.game.state.AbilityIdentityLedger
import leyline.testkit.Board
import leyline.testkit.BoardTest
import leyline.testkit.lostPlays
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq

/**
 * A hand cast no cast rail describes, such as bestow, prototype or More Than
 * Meets the Eye, is still offered: a Cast carrying the ability's own keyword
 * row as `alternativeGrpId`, beside the printed cast.
 */
class UnrailedAlternativeCastTest :
    BoardTest({
        data class Row(
            val card: String,
            val land: String,
            val isKeywordCast: (SpellAbility) -> Boolean,
            /** A creature the keyword cast can target, for bestow. */
            val battlefield: List<String> = emptyList(),
        )

        val rows =
            listOf(
                Row("Nimbus Naiad", "Island", { it.alternativeCost?.name == "Bestow" }, listOf("Grizzly Bears")),
                Row("Spotter Thopter", "Island", { it.hasParam("Prototype") }),
                Row("Slicer, Hired Muscle", "Mountain", { it.alternativeCost?.name == "MTMtE" }),
            )

        fun Board.handCasts(card: String): List<Pair<wotc.mtgo.gre.external.messaging.Messages.Action, SpellAbility>> {
            val projection =
                ActionMapper.buildProjectionFromSnapshot(
                    1,
                    SnapshotCapture.run(game, bridge, "test-match", 0),
                    bridge,
                    PriorityActionCandidates.query(game, human),
                )
            return projection.offers.mapNotNull { offer ->
                val cast = offer.command as? PlayerAction.CastSpell ?: return@mapNotNull null
                val ability = cast.ability ?: return@mapNotNull null
                (offer.action to ability).takeIf { offer.action.actionType == ActionType.Cast && ability.hostCard.name == card }
            }
        }

        test("a payable keyword cast is offered even when an unpayable cast with the same identity comes first") {
            val board =
                startWithBoard { _, human, _ ->
                    repeat(9) { addCard("Island", human, ZoneType.Battlefield) }
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                    addCard("Nimbus Naiad", human, ZoneType.Hand)
                }
            val naiad =
                board.human
                    .getZone(forge.game.zone.ZoneType.Hand)
                    .cards
                    .single()
            val bestow = getAllCastableAbilities(naiad, board.human).single { it.alternativeCost?.name == "Bestow" }
            // Same ability and mana cost, plus a sacrifice the player cannot pay.
            val unpayable = bestow.copy().apply { setPayCosts(Cost("4 U Sac<1/Mountain>", false)) }
            val builder = ActionsAvailableReq.newBuilder()
            val active = mutableListOf<SpellAbility>()
            ActionMapper.addHandAltCostCastActions(
                bridge = board.bridge,
                card = naiad,
                player = board.human,
                instanceId = 1,
                grpId = 1,
                altCosts = emptyList(),
                builder = builder,
                castable = listOf(unpayable, bestow),
                primary = null,
                onActive = { _, _, ability -> active += ability },
            )
            assertSoftly {
                active.map { it === bestow } shouldBe listOf(true)
                builder.inactiveActionsCount shouldBe 0
            }
        }

        rows.forEach { row ->
            test("${row.card}'s keyword cast is offered beside its printed cast") {
                val board =
                    startWithBoard { _, human, _ ->
                        repeat(9) { addCard(row.land, human, ZoneType.Battlefield) }
                        row.battlefield.forEach { addCard(it, human, ZoneType.Battlefield) }
                        addCard(row.card, human, ZoneType.Hand)
                    }
                val casts = board.handCasts(row.card)
                val (keyword, printed) = casts.partition { (_, ability) -> row.isKeywordCast(ability) }
                assertSoftly {
                    withClue("casts ${casts.map { it.second.description }}") {
                        keyword shouldHaveSize 1
                        printed shouldHaveSize 1
                    }
                    keyword.single().first.alternativeGrpId shouldBeGreaterThan 0
                    printed.single().first.alternativeGrpId shouldBe 0
                    keyword
                        .single()
                        .first.manaCostList
                        .all { it.abilityGrpId == keyword.single().first.alternativeGrpId } shouldBe true
                    board.bridge.abilityIdentities.ledger
                        .missedByReason()
                        .getValue("${AbilityIdentityLedger.Site.CastRail.label}/no-rail") shouldBeGreaterThan 0
                    board.offerDiff().lostPlays().shouldBeEmpty()
                }
            }

            test("${row.card}'s keyword cast is inactive when the player cannot pay it") {
                val board =
                    startWithBoard { _, human, _ ->
                        addCard(row.land, human, ZoneType.Battlefield)
                        row.battlefield.forEach { addCard(it, human, ZoneType.Battlefield) }
                        addCard(row.card, human, ZoneType.Hand)
                    }
                val actions = board.actions()
                assertSoftly {
                    board.handCasts(row.card).shouldBeEmpty()
                    actions.inactiveActionsList.count { it.actionType == ActionType.Cast && it.alternativeGrpId > 0 } shouldBe 1
                    board.offerDiff().lostPlays().shouldBeEmpty()
                }
            }
        }
    })

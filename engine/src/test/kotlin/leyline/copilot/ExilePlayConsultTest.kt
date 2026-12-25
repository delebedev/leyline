package leyline.copilot

import forge.game.zone.ZoneType
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.bridge.getAllCastableAbilities
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.mapping.CastDisplayCost
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ManaRequirement

/** A card the prompt offers from exile is played from there on a rebuilt board, as it is in the running game. */
class ExilePlayConsultTest :
    SessionTest({
        fun board(
            hand: String,
            battlefield: String,
            library: String,
        ) = """
            [metadata]
            Name:Exile play consult
            Goal:Survive
            Turns:6
            Difficulty:Tutorial
            Description:Play a card from exile.
            [state]
            ActivePlayer=Human
            ActivePhase=Main2
            HumanLife=20
            AILife=20
            humanhand=$hand
            humanbattlefield=$battlefield
            humanlibrary=$library
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        fun MatchFlowHarness.exiled(name: String): Int =
            bridge
                .getOrAllocInstanceId(
                    ForgeCardId(
                        human
                            .getZone(ZoneType.Exile)
                            .cards
                            .single { it.name == name }
                            .id,
                    ),
                ).value

        fun MatchFlowHarness.lastOffers(): GREToClientMessage = allMessages.last { it.hasActionsAvailableReq() }

        val impulse = { battlefield: String, library: String -> board("Reckless Impulse", battlefield, library) }

        for (source in listOf("live", "snapshot")) {
            for ((card, puzzle) in listOf(
                "Mountain" to impulse("Mountain;Mountain", "Mountain;Craw Wurm;Forest;Forest"),
                "Raging Goblin" to impulse("Mountain;Mountain;Mountain", "Raging Goblin;Craw Wurm;Forest;Forest"),
            )) {
                session("The $source consult plays $card from exile", puzzle = puzzle) {
                    castSpellByName("Reckless Impulse").shouldBeTrue()
                    passUntil(maxPasses = 4) { human.getZone(ZoneType.Exile).size() == 2 }.shouldBeTrue()
                    val proposal = consult(source, lastOffers())
                    proposal.card?.instanceId shouldBe exiled(card)
                    deliver(proposal)
                    passUntil(maxPasses = 4) { human.getZone(ZoneType.Exile).size() == 1 }.shouldBeTrue()
                }
            }

            session(
                "The $source consult casts an airbent card for its {2}",
                puzzle = board("Airbending Lesson", "Plains;Plains;Plains;Plains;Plains;Hill Giant", "Craw Wurm;Forest;Forest"),
            ) {
                castSpellByName("Airbending Lesson").shouldBeTrue()
                selectTargets(listOf(human.battlefield.iid("Hill Giant")))
                passUntil(maxPasses = 4) { human.getZone(ZoneType.Exile).size() == 1 }.shouldBeTrue()
                val proposal = consult(source, lastOffers())
                proposal.card?.instanceId shouldBe exiled("Hill Giant")
                deliver(proposal)
                passUntil(maxPasses = 4) { human.getZone(ZoneType.Battlefield).cards.any { it.name == "Hill Giant" } }.shouldBeTrue()
            }
        }

        session(
            "The rebuilt permission has the offer's cost, and only an offered card has it",
            puzzle = board("Reckless Impulse;Raging Goblin", "Mountain;Mountain;Mountain", "Craw Wurm;Hill Giant;Forest;Forest"),
        ) {
            castSpellByName("Reckless Impulse").shouldBeTrue()
            passUntil(maxPasses = 4) { human.getZone(ZoneType.Exile).size() == 2 }.shouldBeTrue()
            val wurm = exiled("Craw Wurm")
            // One land is left: it pays for the Goblin in hand, not for an exiled card, so neither is offered.
            val notOffered = lastOffers()
            val board = state()

            fun costs(cost: List<ManaRequirement>?): Map<String, List<List<ManaRequirement>>> {
                val offer =
                    Action
                        .newBuilder()
                        .setActionType(ActionType.Cast)
                        .setInstanceId(wurm)
                        .addAllManaCost(cost.orEmpty())
                val prompt = notOffered.toBuilder()
                if (cost != null) prompt.actionsAvailableReqBuilder.addActions(offer)
                val rebuilt = SnapshotHydration.hydrateWithReport(board, 1, TestCardRegistry.repo, prompt = prompt.build()).bridge
                try {
                    val player = checkNotNull(rebuilt.getPlayer(SeatId(1)))
                    return player.getZone(ZoneType.Exile).cards.associate { card ->
                        card.name to
                            getAllCastableAbilities(card, player, checkTiming = false)
                                .filter { it.mayPlay != null }
                                .map { CastDisplayCost.requirements(it, player, null) }
                    }
                } finally {
                    rebuilt.teardownResources()
                }
            }

            fun mana(
                color: ManaColor,
                count: Int,
            ) = ManaRequirement
                .newBuilder()
                .addColor(color)
                .setCount(count)
                .build()

            costs(null) shouldBe mapOf("Craw Wurm" to emptyList(), "Hill Giant" to emptyList())
            val printed = listOf(mana(ManaColor.Generic, 4), mana(ManaColor.Green_afc9, 2))
            for (cost in listOf(printed, emptyList(), listOf(mana(ManaColor.Generic, 2)))) {
                costs(cost).mapValues { (_, casts) -> casts.map { it.toSet() } } shouldBe
                    mapOf("Craw Wurm" to listOf(cost.toSet()), "Hill Giant" to emptyList())
            }
        }
    })

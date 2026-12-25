package leyline.copilot

import forge.card.MagicColor
import forge.game.mana.Mana
import forge.game.player.Player
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.bridge.getAllCastableAbilities
import leyline.bridge.types.SeatId
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.CastDisplayCost
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AutoTapSolution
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
            exile: String = "",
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
            humanexile=$exile
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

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
                    proposal.card?.instanceId shouldBe human.exile.iid(card)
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
                proposal.card?.instanceId shouldBe human.exile.iid("Hill Giant")
                deliver(proposal)
                passUntil(maxPasses = 4) { human.getZone(ZoneType.Battlefield).cards.any { it.name == "Hill Giant" } }.shouldBeTrue()
            }
        }

        fun offer(
            card: Int,
            vararg cost: Pair<ManaColor, Int>,
            type: ActionType = ActionType.Cast,
            alternative: Int = 0,
            payable: Boolean = true,
        ): Action =
            Action
                .newBuilder()
                .setActionType(type)
                .setInstanceId(card)
                .setAlternativeGrpId(alternative)
                .apply { if (payable) autoTapSolution = AutoTapSolution.getDefaultInstance() }
                .addAllManaCost(
                    cost.map { (color, count) ->
                        ManaRequirement
                            .newBuilder()
                            .addColor(color)
                            .setCount(count)
                            .build()
                    },
                ).build()

        /** Reads seat 1 on the board rebuilt with [offers] added to the prompt. */
        fun <T> MatchFlowHarness.rebuilt(
            vararg offers: Action,
            read: (Player, SnapshotFidelityReport) -> T,
        ): T {
            val prompt = lastOffers().toBuilder()
            offers.forEach { prompt.actionsAvailableReqBuilder.addActions(it) }
            val hydrated = SnapshotHydration.hydrateWithReport(state(), 1, bridge.cardRepository, prompt = prompt.build())
            return try {
                read(checkNotNull(hydrated.bridge.getPlayer(SeatId(1))), hydrated.fidelity)
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        /** Each permitted cast from exile, as the face's name and its cost. */
        fun casts(player: Player): Set<Pair<String, Set<Pair<ManaColor, Int>>>> =
            player
                .getZone(ZoneType.Exile)
                .cards
                .flatMap { getAllCastableAbilities(it, player, checkTiming = false) }
                .filter { it.mayPlay != null }
                .mapTo(mutableSetOf()) { cast ->
                    cast.cardState.name to
                        CastDisplayCost.requirements(cast, player, null).mapTo(mutableSetOf()) { it.colorList.single() to it.count }
                }

        fun lost(report: SnapshotFidelityReport): List<Int> = report.features.single { it.feature == "exile_plays" }.instanceIds

        val lands = "Mountain;Mountain;Mountain;Mountain;Forest;Forest;Swamp;Swamp"

        session(
            "The rebuilt permission has the offer's cost, and only an offered card has it",
            puzzle = board("Raging Goblin", lands, "Forest", exile = "Craw Wurm;Hill Giant"),
        ) {
            val wurm = human.exile.iid("Craw Wurm")
            rebuilt { player, _ -> casts(player) } shouldBe emptySet()
            for (cost in listOf(
                arrayOf(ManaColor.Generic to 4, ManaColor.Green_afc9 to 2),
                arrayOf(),
                arrayOf(ManaColor.Generic to 2),
            )) {
                rebuilt(offer(wurm, *cost)) { player, report -> casts(player) to lost(report) } shouldBe
                    (setOf("Craw Wurm" to cost.toSet()) to emptyList())
            }
        }

        session(
            "An airbent card costs less with a discount, and an offer without a known cost stays unplayable",
            puzzle = board("Raging Goblin", "Goblin Warchief;$lands", "Forest", exile = "Raging Goblin"),
        ) {
            val goblin = human.exile.iid("Raging Goblin")
            val one = ManaColor.Generic to 1

            rebuilt(
                offer(goblin, one, alternative = KeywordAbilityIds.AIRBEND),
            ) { player, report -> casts(player) to lost(report) } shouldBe
                (setOf("Raging Goblin" to setOf(one)) to emptyList())
            rebuilt(offer(goblin, one)) { player, report -> casts(player) to lost(report) } shouldBe
                (emptySet<Pair<String, Set<Pair<ManaColor, Int>>>>() to listOf(goblin))
        }

        session(
            "Mana of any type pays for an offered cast that this board could not pay for otherwise",
            puzzle = board("Craw Wurm", "Mountain;Mountain", "Forest", exile = "Grizzly Bears;Craw Wurm"),
            fullControl = true,
        ) {
            val bears = human.exile.iid("Grizzly Bears")
            val wurm = human.exile.iid("Craw Wurm")

            val affordable = offer(bears, ManaColor.Generic to 1, ManaColor.Green_afc9 to 1)
            val tooExpensive = offer(wurm, ManaColor.Generic to 4, ManaColor.Green_afc9 to 2)
            val withoutPayment = offer(bears, ManaColor.Generic to 1, ManaColor.Green_afc9 to 1, payable = false)

            fun proposed(offer: Action): Int? {
                val prompt = lastOffers().toBuilder().apply { actionsAvailableReqBuilder.addActions(offer) }.build()
                return SnapshotConsult
                    .consult(state(), prompt, 1, bridge.cardRepository)
                    .proposal.card
                    ?.instanceId
            }

            assertSoftly {
                rebuilt(affordable, tooExpensive) { _, report -> lost(report) } shouldBe listOf(wurm)
                proposed(affordable) shouldBe bears
                // The prompt also lists casts that the player cannot pay for; these have no auto-tap solution.
                rebuilt(withoutPayment) { player, report -> casts(player).size to lost(report) } shouldBe (1 to emptyList())
                proposed(withoutPayment) shouldBe null
            }
            // With two red mana floating, the same offer may be one that they pay for: not proposed, but reported.
            repeat(2) { human.manaPool.addMana(Mana(MagicColor.RED, human.getZone(ZoneType.Battlefield).cards.first(), null, human)) }
            assertSoftly {
                proposed(withoutPayment) shouldBe null
                rebuilt(withoutPayment) { player, report -> casts(player).size to lost(report) } shouldBe (1 to listOf(bears))
            }
        }

        session(
            "Each offered face gets its own permission, also where both cost the same",
            puzzle = board("Raging Goblin", lands, "Forest", exile = "Murderous Rider"),
            forgeCatalog = true,
        ) {
            val rider = human.exile.iid("Murderous Rider")
            val cost = arrayOf(ManaColor.Generic to 1, ManaColor.Black_afc9 to 2)
            val creature = offer(rider, *cost)
            val adventure = offer(rider, *cost, type = ActionType.CastAdventure)

            fun names(vararg offers: Action) = rebuilt(*offers) { player, _ -> casts(player).map { it.first }.toSet() }

            assertSoftly {
                names(creature) shouldBe setOf("Murderous Rider")
                names(adventure) shouldBe setOf("Swift End")
                names(creature, adventure) shouldBe setOf("Murderous Rider", "Swift End")
            }
        }

        session(
            "An offered cast does not allow the land on the card's back face",
            puzzle = board("Raging Goblin", lands, "Forest", exile = "Kazandu Mammoth"),
            forgeCatalog = true,
        ) {
            val airbent = offer(human.exile.iid("Kazandu Mammoth"), ManaColor.Generic to 2, alternative = KeywordAbilityIds.AIRBEND)
            rebuilt(airbent) { player, _ ->
                val mammoth = player.getZone(ZoneType.Exile).cards.single()
                casts(player).map { it.first } to mammoth.getAllPossibleAbilities(player, true).count { it.isLandAbility }
            } shouldBe (listOf("Kazandu Mammoth") to 0)
        }
    })

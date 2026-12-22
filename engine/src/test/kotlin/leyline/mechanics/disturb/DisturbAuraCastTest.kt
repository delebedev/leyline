package leyline.mechanics.disturb

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.bridge.ActionAvailability
import leyline.bridge.getAllCastableAbilities
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType

/**
 * Disturb cards whose back face is an Aura: the graveyard cast needs a legal object for the back
 * face's Enchant ability, which the front face shown in the graveyard does not have.
 */
class DisturbAuraCastTest :
    SessionTest({
        // The land in hand keeps the priority window open when the graveyard cast is not offered.
        fun board(
            graveyard: String,
            lands: String,
            creatures: String = "",
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Forest
            humangraveyard=$graveyard
            humanbattlefield=$lands$creatures
            humanlibrary=Plains
            ailibrary=Plains
            """.trimIndent()

        val dorotheaLands = "Plains;Island;Plains"

        fun MatchFlowHarness.graveyardCasts(card: String): List<Action> {
            val iid = human.graveyard.iid(card)
            return allMessages
                .asReversed()
                .first { it.hasActionsAvailableReq() }
                .actionsAvailableReq
                .actionsList
                .filter { it.actionType == ActionType.Cast && it.instanceId == iid }
        }

        for (
        (card, land) in
        listOf(
            "Lantern Bearer" to "Island",
            "Drogskol Infantry" to "Plains",
            "Twinblade Geist" to "Plains",
            "Mischievous Catgeist" to "Island",
        )
        ) {
            val lands = List(4) { land }.joinToString(";")
            session("$card is an active graveyard cast with a creature to enchant", puzzle = board(card, lands, ";Grizzly Bears")) {
                graveyardCasts(card) shouldHaveSize 1
            }

            session("$card is not an active graveyard cast without a creature", puzzle = board(card, lands)) {
                graveyardCasts(card).shouldBeEmpty()
            }
        }

        session(
            "an Aura that enchants a player needs no creature",
            puzzle = board("Faithbound Judge", List(7) { "Plains" }.joinToString(";")),
        ) {
            graveyardCasts("Faithbound Judge") shouldHaveSize 1
        }

        session("Dorothea is not an active graveyard cast without a creature", puzzle = board("Dorothea, Vengeful Victim", dorotheaLands)) {
            graveyardCasts("Dorothea, Vengeful Victim").shouldBeEmpty()
        }

        session(
            "Dorothea asks for a creature and resolves attached to it as Dorothea's Retribution",
            puzzle = board("Dorothea, Vengeful Victim", dorotheaLands, ";Grizzly Bears;Centaur Courser"),
        ) {
            val dorothea = human.graveyard.card("Dorothea, Vengeful Victim")
            val offered = getAllCastableAbilities(dorothea, human).single()
            ActionAvailability.canExecute(offered, human)
            assertSoftly {
                offered.hostCard shouldBe dorothea
                offered.targets.size shouldBe 0
                dorothea.name shouldBe "Dorothea, Vengeful Victim"
            }

            val bears = human.battlefield.iid("Grizzly Bears")
            val courser = human.battlefield.iid("Centaur Courser")
            val targets = after { submitAction(graveyardCasts("Dorothea, Vengeful Victim").single()) }.expectOneSelectTargetsReq()
            targets.targetsList.flatMap { it.targetsList }.map { it.targetInstanceId } shouldContainExactlyInAnyOrder listOf(bears, courser)

            selectTargets(listOf(bears))
            passUntilResolved(maxPasses = 8)

            val aura = human.battlefield.card("Dorothea's Retribution")
            assertSoftly {
                aura.isAura shouldBe true
                aura.enchantingCard?.name shouldBe "Grizzly Bears"
                human.getZone(ZoneType.Graveyard).cards.shouldBeEmpty()
            }
        }
    })

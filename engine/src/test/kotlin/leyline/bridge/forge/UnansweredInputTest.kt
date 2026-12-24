package leyline.bridge.forge

import forge.card.mana.ManaCost
import forge.game.card.Card
import forge.game.card.CardCollection
import forge.game.mana.ManaCostBeingPaid
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import forge.gamemodes.match.input.InputConfirm
import forge.gamemodes.match.input.InputPassPriority
import forge.gamemodes.match.input.InputPayManaOfCostPayment
import forge.gamemodes.match.input.InputSelectCardsFromList
import forge.gamemodes.match.input.InputSelectEntitiesFromList
import forge.gamemodes.match.input.InputSyncronizedBase
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.ContainedFault
import leyline.FaultContainment
import leyline.bridge.coord.GameLoopController
import leyline.testkit.BoardTest
import java.util.concurrent.TimeUnit

class UnansweredInputTest :
    BoardTest({
        afterEach { FaultContainment.reporter = null }

        fun desk(): Desk {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Skystreamer", human, ZoneType.Hand)
                    addCard("Contentious Plan", human, ZoneType.Hand)
                    addCard("Forest", human, ZoneType.Battlefield)
                }
            board.bridge.teardownResources()
            return Desk(board.human.controller as PlayerController)
        }

        test("an input with a refusal is refused and reported, and the game thread goes on") {
            val desk = desk()
            val faults = mutableListOf<ContainedFault>()
            FaultContainment.reporter = { faults += it }
            var confirmed: Boolean? = null
            val payment = desk.payment()
            val optional = desk.selection(cancel = true)
            desk.controller.game.stack
                .add(desk.spell)

            val failure =
                desk.playOnGameThread {
                    confirmed = InputConfirm.confirm(desk.controller, desk.spell, "Do it?")
                    payment.showAndWait()
                    optional.showAndWait()
                }

            assertSoftly {
                failure.shouldBeNull()
                confirmed shouldBe false
                payment.isPaid.shouldBeFalse()
                desk.land.isTapped.shouldBeFalse()
                optional.hasCancelled() shouldBe true
                optional.selected.shouldBeEmpty()
                desk.controller.inputQueue.input
                    .shouldBeNull()
                faults.first().message shouldBe
                    "Nobody can answer Forge's InputConfirm for Skystreamer (${desk.spell.description}); it is declined"
                faults.map { it.card to it.listing } shouldBe
                    listOf("InputConfirm", "InputPayManaOfCostPayment", "InputSelectCardsFromList").map { "Skystreamer" to it }
            }
        }

        test("an input without a refusal ends the game loop with an error that names it") {
            for ((name, open) in listOf<Pair<String, (Desk) -> InputSyncronizedBase>>(
                "InputConfirm" to { InputConfirm(it.controller, "Which first?", "Play", "Draw", true, null, it.spell) },
                "InputSelectCardsFromList" to { it.selection(cancel = false) },
                "InputPassPriority" to { InputPassPriority(it.controller) },
                "InputSelectEntitiesFromList" to
                    { InputSelectEntitiesFromList(it.controller, 0, 1, CardCollection(it.land), it.proliferate) },
            )) {
                val desk = desk()
                val input = open(desk)
                val failure = desk.playOnGameThread { input.showAndWait() }
                failure.shouldBeInstanceOf<UnansweredInputException>()
                failure.message!!.substringAfter("Forge's ").substringBefore(" for ") shouldBe name
            }
        }

        test("a test run fails even where the input could be refused") {
            val desk = desk()
            shouldThrow<UnansweredInputException> { InputConfirm.confirm(desk.controller, desk.spell, "Do it?") }
        }
    })

/** A player whose controller Forge may ask through a desktop input. */
private class Desk(
    val controller: PlayerController,
) {
    val land: Card = controller.player.getCardsIn(ZoneType.Battlefield).single { it.name == "Forest" }
    val spell = spellInHand("Skystreamer")
    val proliferate = spellInHand("Contentious Plan")

    private fun spellInHand(name: String): SpellAbility =
        controller.player
            .getCardsIn(ZoneType.Hand)
            .single { it.name == name }
            .firstSpellAbility

    fun payment() = InputPayManaOfCostPayment(controller, ManaCostBeingPaid(ManaCost.get(1)), spell, controller.player, null, true)

    fun selection(cancel: Boolean) =
        object : InputSelectCardsFromList(controller, 1, 1, CardCollection(land), spell) {
            override fun showMessage() {
                super.showMessage()
                // Forge's delayed lock screen may write here, over an input that has just opened.
                controller.gui.updateButtons(null, "", "", false, false, false)
            }
        }.apply { setCancelAllowed(cancel) }

    /** Runs [questions] as a match does, containing faults, and returns what ended the game loop, if anything did. */
    fun playOnGameThread(questions: () -> Unit): Throwable? {
        val loop = GameLoopController(controller.game)
        loop.launchGameThread("desktop input") { FaultContainment.withPolicy(rethrow = false, questions) }
        val thread = checkNotNull(loop.getEngineThread())
        thread.join(TimeUnit.SECONDS.toMillis(10))
        check(!thread.isAlive) { "The game thread still waits: ${thread.stackTrace.take(8)}" }
        return loop.failure
    }
}

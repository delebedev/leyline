package leyline.bridge.handoff

import forge.card.ICardFace
import forge.game.GameEntity
import forge.game.card.Card
import forge.game.card.CardCollectionView
import forge.game.spellability.SpellAbility
import forge.player.PlayerControllerHuman
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.BoardTest
import java.util.function.Predicate

class CardNameInputGateTest :
    BoardTest({
        val puzzle =
            """
            [metadata]
            Name:Name validation budget
            Goal:Survive
            Turns:3
            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=Demonic Consultation
            humanbattlefield=Swamp
            humanlibrary=Forest
            ailibrary=Plains
            """.trimIndent()

        test("inherited card validity retries re-prompt with feedback until a valid name arrives") {
            val board = startPuzzleAtMain1(puzzle)
            val source = board.human.getCardsIn(forge.game.zone.ZoneType.Hand).first()
            val sa = source.spellAbilities.first()
            val feedback = mutableListOf<String?>()
            val answers = ArrayDeque(listOf("Forest", "Grizzly Bears"))
            val gate =
                CardNameInputGate(
                    NameRuntime { interaction ->
                        feedback += interaction.validationMessage
                        answers.removeFirst()
                    },
                )
            val controller =
                object : PlayerControllerHuman(board.game, board.human, board.human.lobbyPlayer) {
                    override fun chooseSingleCardFace(
                        sa: SpellAbility,
                        message: String,
                        cpp: Predicate<ICardFace>,
                        name: String,
                    ): ICardFace = gate.await(sa, message, cpp)
                }
            controller.chooseCardName(sa, Predicate { true }, "Creature", "Name a creature card.") shouldBe "Grizzly Bears"
            feedback shouldBe listOf(null, null)
        }

        test("unknown or oversized names re-prompt with feedback instead of resolving a face") {
            val board = startPuzzleAtMain1(puzzle)
            val sa =
                board.human
                    .getCardsIn(forge.game.zone.ZoneType.Hand)
                    .first()
                    .spellAbilities
                    .first()
            val feedback = mutableListOf<String?>()
            val answers = ArrayDeque(listOf("Not A Card", "x".repeat(CardNameInputGate.MAX_INPUT_LENGTH + 1), " Island "))
            val gate =
                CardNameInputGate(
                    NameRuntime { interaction ->
                        feedback += interaction.validationMessage
                        answers.removeFirst()
                    },
                )
            assertSoftly {
                gate.await(sa, "Name a card.", Predicate { true }).name shouldBe "Island"
                feedback.first() shouldBe null
                feedback.drop(1).all { it != null } shouldBe true
                feedback.size shouldBe 3
            }
        }
    })

private class NameRuntime(
    private val answer: (BlockingInteraction.CardName) -> String,
) : BlockingInteractionRuntime {
    override fun awaitCardName(interaction: BlockingInteraction.CardName): String = answer(interaction)

    override fun awaitOptional(
        interaction: BlockingInteraction.Optional,
        timeoutMs: Long?,
        defaultOnTimeout: Boolean,
    ): Boolean = error("unused")

    override fun awaitNumeric(
        interaction: BlockingInteraction.Numeric,
        timeoutMs: Long?,
    ): Int = error("unused")

    override fun awaitDamage(
        interaction: BlockingInteraction.Damage,
        attacker: Card,
        blockers: CardCollectionView,
        defender: GameEntity?,
        timeoutMs: Long?,
        fallback: () -> MutableMap<Card?, Int>?,
    ): MutableMap<Card?, Int>? = error("unused")

    override fun takeCachedDamage(
        attacker: Card,
        blockers: CardCollectionView,
    ): MutableMap<Card?, Int>? = null
}

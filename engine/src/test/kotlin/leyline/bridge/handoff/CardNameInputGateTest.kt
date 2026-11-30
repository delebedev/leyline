package leyline.bridge.handoff

import forge.card.ICardFace
import forge.game.GameEntity
import forge.game.card.Card
import forge.game.card.CardCollectionView
import forge.game.spellability.SpellAbility
import forge.player.PlayerControllerHuman
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.copilot.DefaultDecisions
import leyline.copilot.SimDecision
import leyline.game.bundle.CardNameInteractionMaterializer
import leyline.game.bundle.LogicalSequencePlanner
import leyline.game.state.ProjectionState
import leyline.testkit.BoardTest
import leyline.testkit.MatchFlowHarness
import leyline.tooling.simclient.ActionAttemptLedger
import leyline.tooling.simclient.GreedyPromptPolicy
import leyline.tooling.simclient.SimPromptLedger
import leyline.tooling.simclient.SimPromptResponseValue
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

        fun nameController(
            board: leyline.testkit.Board,
            gate: CardNameInputGate,
        ) = object : PlayerControllerHuman(board.game, board.human, board.human.lobbyPlayer) {
            override fun chooseCardName(
                sa: SpellAbility,
                cpp: Predicate<ICardFace>,
                valid: String,
                message: String,
            ): String = gate.withValidityRetries { super.chooseCardName(sa, cpp, valid, message) }

            override fun chooseSingleCardFace(
                sa: SpellAbility,
                message: String,
                cpp: Predicate<ICardFace>,
                name: String,
            ): ICardFace = gate.await(sa, message, cpp)
        }

        test("a name Forge's validity check rejects is re-asked with validation feedback") {
            val board = startPuzzleAtMain1(puzzle)
            val sa =
                board.human
                    .getCardsIn(forge.game.zone.ZoneType.Hand)
                    .first()
                    .spellAbilities
                    .first()
            val feedback = mutableListOf<String?>()
            val answers = ArrayDeque(listOf("Forest", "Grizzly Bears"))
            val gate =
                CardNameInputGate(
                    NameRuntime { interaction ->
                        feedback += interaction.validationMessage
                        answers.removeFirst()
                    },
                )
            nameController(board, gate).chooseCardName(sa, Predicate { true }, "Creature", "Name a creature card.") shouldBe
                "Grizzly Bears"
            assertSoftly {
                feedback.size shouldBe 2
                feedback[0] shouldBe null
                feedback[1] shouldNotBe null
            }
        }

        test("bot policies move past a name Forge's validity check rejects") {
            val board = startPuzzleAtMain1(puzzle)
            val sa =
                board.human
                    .getCardsIn(forge.game.zone.ZoneType.Hand)
                    .first()
                    .spellAbilities
                    .first()
            val planner = LogicalSequencePlanner()
            val bot = MatchFlowHarness()
            val copilot = mutableListOf<SimDecision.CardName?>()
            val gate =
                CardNameInputGate(
                    NameRuntime { interaction ->
                        check(copilot.size < 2) { "The bot repeated a rejected name" }
                        val request =
                            CardNameInteractionMaterializer
                                .prepare(1, ProjectionState(), planner, interaction)
                                .bundle.messages
                                .single { it.hasStringInputReq() }
                        copilot += DefaultDecisions.cardName(request)
                        bot.allMessages += request
                        val prompt = checkNotNull(SimPromptLedger(bot).activePrompt())
                        val answer = GreedyPromptPolicy(bot).respondToPrompt(prompt, ActionAttemptLedger { 1 }).value
                        ((answer as SimPromptResponseValue.Decision).decision as SimDecision.CardName).name
                    },
                )
            nameController(board, gate).chooseCardName(sa, Predicate { true }, "Card.nonCreature", "Name a noncreature card.") shouldBe
                DefaultDecisions.CARD_NAME_CANDIDATES[1]
            copilot shouldBe listOf(SimDecision.CardName(DefaultDecisions.CARD_NAME_CANDIDATES[0]), null)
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

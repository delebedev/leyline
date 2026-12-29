package leyline.game.bundle

import leyline.bridge.handoff.BlockingInteraction
import leyline.game.state.ProjectionState
import leyline.game.state.ProjectionTransition
import wotc.mtgo.gre.external.messaging.Messages.*

/** Prepares the source-bound text-input compatibility envelope without a catalog option list. */
internal object CardNameInteractionMaterializer {
    fun prepare(
        seatId: Int,
        prior: ProjectionState,
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.CardName,
    ): BlockingInteractionMaterializer.Prepared {
        val editor = prior.editor()
        val sourceId = editor.identities.getOrAlloc(interaction.sourceId).value
        val gameStateId = counter.nextGsId()
        val pending =
            GameStateMessage
                .newBuilder()
                .setType(GameStateType.Diff)
                .setGameStateId(gameStateId)
                .setPendingMessageCount(1)
                .setUpdate(GameStateUpdate.SendAndRecord)
                .build()
        return prepared(seatId, counter, interaction, sourceId, pending, transition(prior, editor.freeze()))
    }

    /** Puts [state], which already shows what the player may look at, and the request in one bundle. */
    fun prepared(
        seatId: Int,
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.CardName,
        sourceId: Int,
        state: GameStateMessage,
        transition: ProjectionTransition?,
        closesPlaybackFrame: Boolean = false,
    ): BlockingInteractionMaterializer.Prepared {
        val gameStateId = state.gameStateId
        val stateMessage =
            GREToClientMessage
                .newBuilder()
                .setType(GREMessageType.GameStateMessage_695e)
                .addSystemSeatIds(seatId)
                .setGameStateId(gameStateId)
                .setMsgId(counter.nextMsgId())
                .setGameStateMessage(state)
                .build()
        val request =
            GREToClientMessage
                .newBuilder()
                .setType(GREMessageType.StringInputReq_695e)
                .addSystemSeatIds(seatId)
                .setGameStateId(gameStateId)
                .setMsgId(counter.nextMsgId())
                .setStringInputReq(StringInputReq.newBuilder().setSourceId(sourceId))
                .setPrompt(prompt(interaction))
                .setAllowCancel(AllowCancel.No_a526)
                .build()
        return BlockingInteractionMaterializer.Prepared(
            BundleBuilder.BundleResult(listOf(stateMessage, request), actionGameStateId = gameStateId),
            transition,
            closesPlaybackFrame,
        )
    }

    private fun transition(
        prior: ProjectionState,
        next: ProjectionState,
    ): ProjectionTransition? = if (next.copy(revision = prior.revision) != prior) ProjectionTransition(prior.revision, next) else null

    private fun prompt(interaction: BlockingInteraction.CardName): Prompt {
        val prompt = Prompt.newBuilder()

        fun parameter(
            name: String,
            value: String,
        ) {
            prompt.addParameters(
                PromptParameter
                    .newBuilder()
                    .setParameterName(name)
                    .setType(ParameterType.NonLocalizedString)
                    .setStringValue(value),
            )
        }
        parameter("choiceKind", "cardName")
        parameter("instruction", interaction.instruction)
        interaction.validationMessage?.let { parameter("validationError", it) }
        return prompt.build()
    }
}

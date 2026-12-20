package leyline.game.bundle

import leyline.bridge.types.ForgeCardId
import leyline.game.mapping.PromptIds
import leyline.game.state.ProjectionState
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.Prompt

/** One opening-hand ability a player may use before the first turn: its hand card and the ability's catalog row. */
data class OpeningHandOffer(
    val sourceId: ForgeCardId,
    val cardGrpId: Int,
    val abilityGrpId: Int,
)

/** One opening-hand action per offer, each naming its hand card and opening-hand ability, then a pass. */
internal fun GREToClientMessage.Builder.setOpeningHandActions(
    offers: List<OpeningHandOffer>,
    editor: ProjectionState.Editor,
) {
    val actions = ActionsAvailableReq.newBuilder()
    offers.forEach { offer ->
        actions.addActions(
            Action
                .newBuilder()
                .setActionType(ActionType.OpeningHandAction)
                .setInstanceId(editor.identities.getOrAlloc(offer.sourceId).value)
                .setGrpId(offer.cardGrpId)
                .setAbilityGrpId(offer.abilityGrpId),
        )
    }
    actions.addActions(Action.newBuilder().setActionType(ActionType.Pass))
    actionsAvailableReq = actions.build()
    prompt = Prompt.newBuilder().setPromptId(PromptIds.OPENING_HAND_ACTIONS).build()
    allowCancel = AllowCancel.No_a526
}

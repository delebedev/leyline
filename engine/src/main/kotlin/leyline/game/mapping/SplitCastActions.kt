package leyline.game.mapping

import forge.card.CardStateName
import forge.game.card.Card
import forge.game.keyword.Keyword
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import leyline.bridge.ActionAvailability
import leyline.bridge.OfferAccounting
import leyline.game.data.CardRepository
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq

/**
 * Hand casts of a split card: one `Cast` per half, carrying that half's grpId, and for a card with Fuse
 * (CR 702.102) one `Cast` of both halves, carrying the whole card's grpId. Each offer is active when Forge
 * can cast its ability and inactive otherwise.
 */
internal object SplitCastActions {
    fun add(
        card: Card,
        player: Player,
        instanceId: Int,
        builder: ActionsAvailableReq.Builder,
        castable: List<SpellAbility>,
        cardRepository: CardRepository,
        accounting: OfferAccounting,
        onActive: (Action, Int, SpellAbility, Int) -> Unit,
    ) {
        val parentName = card.getOriginalState(CardStateName.Original)?.name ?: return
        val parentGrpId = cardRepository.findGrpIdByName(parentName) ?: return
        for (state in listOf(CardStateName.LeftSplit, CardStateName.RightSplit)) {
            val abilityIndex = castable.indexOfFirst { it.cardStateName == state && it.alternativeCost == null }
            val sa = castable.getOrNull(abilityIndex) ?: continue
            val faceName = card.getState(state)?.name ?: continue
            val faceGrpId =
                cardRepository.findLinkedFaces(parentGrpId).singleOrNull {
                    cardRepository.findNameByGrpId(it) == faceName
                } ?: continue
            emit(sa, abilityIndex, faceGrpId, player, instanceId, builder, accounting, onActive)
        }
        val fusedIndex = castable.indexOfFirst { it.isKeyword(Keyword.FUSE) }
        castable.getOrNull(fusedIndex)?.let { emit(it, fusedIndex, parentGrpId, player, instanceId, builder, accounting, onActive) }
    }

    @Suppress("LongParameterList") // one offer's identity, its Forge ability and where it is published.
    private fun emit(
        sa: SpellAbility,
        abilityIndex: Int,
        grpId: Int,
        player: Player,
        instanceId: Int,
        builder: ActionsAvailableReq.Builder,
        accounting: OfferAccounting,
        onActive: (Action, Int, SpellAbility, Int) -> Unit,
    ) {
        sa.setActivatingPlayer(player)
        val action =
            Action
                .newBuilder()
                .setActionType(ActionType.Cast)
                .setInstanceId(instanceId)
                .setGrpId(grpId)
                .setFacetId(instanceId)
                .setShouldStop(ShouldStopEvaluator.shouldStop(ActionType.Cast))
                .addAllManaCost(CastDisplayCost.requirements(sa, player, null))
                .build()
        if (ActionAvailability.canExecute(sa, player)) {
            builder.addActions(action)
            onActive(action, abilityIndex, sa, grpId)
        } else {
            builder.addInactiveActions(action)
            accounting.inactiveCast(sa, action)
        }
    }
}

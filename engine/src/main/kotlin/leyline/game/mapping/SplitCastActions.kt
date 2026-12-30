package leyline.game.mapping

import forge.card.CardStateName
import forge.game.card.Card
import forge.game.keyword.Keyword
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import leyline.bridge.ActionAvailability
import leyline.bridge.OfferAccounting
import leyline.game.state.GameBridge
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType

/**
 * The half's grpId selects a split spell, the whole card's grpId selects Fuse (CR 702.102).
 * Each has a primary `Cast` and a separate `Cast` per identifiable granted payment.
 */
internal object SplitCastActions {
    fun add(
        card: Card,
        player: Player,
        instanceId: Int,
        inactiveActions: MutableList<Action>,
        castable: List<SpellAbility>,
        bridge: GameBridge,
        accounting: OfferAccounting,
        onActive: (Action, Int, SpellAbility, Int) -> Unit,
    ) {
        val cardRepository = bridge.cardRepository
        val parentName = card.getOriginalState(CardStateName.Original)?.name ?: return
        val parentGrpId = bridge.deckPrintings[card] ?: cardRepository.findGrpIdByName(parentName) ?: return

        fun offer(
            grpId: Int,
            matches: (SpellAbility) -> Boolean,
        ) {
            // Keep Forge's first candidate for each reply key, including the unmarked fallback.
            val seen = mutableSetOf<Int?>()
            for ((index, sa) in castable.withIndex()) {
                if (!matches(sa)) continue
                val row = GrantedAlternativeCosts.abilityGrpId(sa, player, bridge)
                if (row == null &&
                    (GrantedAlternativeCosts.resourceCostGrant(sa) != null || GrantedAlternativeCosts.grantingStatic(sa, player) != null)
                ) {
                    accounting.unaccounted(sa, "no catalog row identifies the granted payment")
                    continue
                }
                if (!seen.add(row)) continue
                emit(sa, index, grpId, row, player, instanceId, inactiveActions, accounting, onActive)
            }
        }

        for (state in listOf(CardStateName.LeftSplit, CardStateName.RightSplit)) {
            val faceName = card.getState(state)?.name ?: continue
            val faceGrpId = cardRepository.findLinkedFaceByName(parentGrpId, faceName) ?: continue
            offer(faceGrpId) { it.cardStateName == state && it.alternativeCost == null }
        }
        offer(parentGrpId) { it.isKeyword(Keyword.FUSE) }
    }

    @Suppress("LongParameterList") // one offer's identity, its Forge ability and where it is published.
    private fun emit(
        sa: SpellAbility,
        abilityIndex: Int,
        grpId: Int,
        row: Int?,
        player: Player,
        instanceId: Int,
        inactiveActions: MutableList<Action>,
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
                .apply { if (row != null) setAlternativeGrpId(row) }
                .addAllManaCost(CastDisplayCost.requirements(sa, player, null, row))
                .build()
        if (ActionAvailability.canExecute(sa, player)) {
            onActive(action, abilityIndex, sa, grpId)
        } else {
            inactiveActions.add(action)
            accounting.inactiveCast(sa, action)
        }
    }
}

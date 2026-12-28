package leyline.game.snapshot

import forge.card.CardStateName
import forge.card.GamePieceType
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.spellability.SpellAbility
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.game.data.CardRepository

/** The visible, effective activated copy layer on an existing card permanent. */
data class PermanentCopy(
    val timestamp: Long,
    val originalGrpId: GrpId,
    val copiedGrpId: GrpId,
    val sourceCardId: ForgeCardId,
    val rootAbilityId: Int,
) {
    companion object {
        fun capture(
            card: Card,
            cards: CardRepository,
        ): PermanentCopy? {
            if (!card.isCloned || card.isFaceDown || card.gamePieceType != GamePieceType.CARD) return null
            val (timestamp, layer) = card.cloneStates.maxBy { it.key }
            val source = layer.source as? SpellAbility ?: return null
            val root = source.rootAbility
            if (source.api != ApiType.Clone || !root.isActivatedAbility || source.hasParam("KeepName") || source.hasParam("NewName")) {
                return null
            }

            // The effective clone can be in Forge's Original slot even when the physical card is on its back face.
            val physicalFace =
                when {
                    card.isBackSide -> card.rules?.splitType?.changedStateName ?: CardStateName.Backside
                    card.isFlipped -> CardStateName.Flipped
                    else -> card.currentStateName
                }
            val original = card.getOriginalState(physicalFace) ?: card.getOriginalState(CardStateName.Original)
            val originalGrpId = original?.name?.let(cards::findGrpIdByNameAnyFace) ?: return null
            val copiedGrpId = GrpIdResolver.resolveCopiedFace(card.currentState, layer.origin, cards) ?: return null
            return PermanentCopy(timestamp, GrpId(originalGrpId), GrpId(copiedGrpId), ForgeCardId(source.hostCard.id), root.id)
        }
    }
}

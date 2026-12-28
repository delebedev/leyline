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

            val original = card.getOriginalState(card.currentStateName) ?: card.getOriginalState(CardStateName.Original)
            val originalGrpId = original?.name?.let(cards::findGrpIdByNameAnyFace) ?: return null
            // Use the resulting copiable state's name, not the live origin card, which can change or leave.
            val copiedGrpId = cards.findGrpIdByNameAnyFace(card.currentState.name) ?: return null
            return PermanentCopy(timestamp, GrpId(originalGrpId), GrpId(copiedGrpId), ForgeCardId(source.hostCard.id), root.id)
        }
    }
}

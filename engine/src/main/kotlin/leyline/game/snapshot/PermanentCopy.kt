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
            printing: Int? = null,
        ): PermanentCopy? {
            if (!card.isCloned || card.isFaceDown || card.gamePieceType != GamePieceType.CARD) return null
            val (timestamp, layer) = card.cloneStates.maxBy { it.key }
            val source = layer.source as? SpellAbility ?: return null
            val root = source.rootAbility
            if (source.api != ApiType.Clone || !root.isActivatedAbility || source.hasParam("KeepName") || source.hasParam("NewName")) {
                return null
            }

            val printed = card.getOriginalState(CardStateName.Original) ?: return null
            // The cloned face can be in Original, a door slot or the synthetic EmptyRoom slot.
            val physicalFace =
                when {
                    card.isBackSide -> card.rules?.splitType?.changedStateName ?: CardStateName.Backside
                    card.isFlipped -> CardStateName.Flipped
                    printed.type.hasSubtype("Room") || card.currentStateName == CardStateName.EmptyRoom -> CardStateName.Original
                    else -> card.currentStateName
                }
            val original = if (physicalFace == CardStateName.Original) printed else card.getOriginalState(physicalFace) ?: printed
            val originalGrpId =
                printing?.let { if (original === printed) it else cards.findLinkedFaceByName(it, original.name) }
                    ?: cards.findGrpIdByNameAnyFace(original.name) ?: return null
            val copied =
                layer.get(CardStateName.Original).takeIf { it.type.hasSubtype("Room") } ?: card.currentState
            val copiedGrpId = GrpIdResolver.resolveCopiedFace(copied, layer.origin, cards) ?: return null
            return PermanentCopy(timestamp, GrpId(originalGrpId), GrpId(copiedGrpId), ForgeCardId(source.hostCard.id), root.id)
        }
    }
}

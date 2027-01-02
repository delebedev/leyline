package leyline.game.snapshot

import forge.card.CardStateName
import forge.card.GamePieceType
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.replacement.ReplacementType
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.game.data.CardRepository

/** The visible, effective copy layer on a card permanent, not the prototype of a created token. */
data class PermanentCopy(
    val timestamp: Long,
    val originalGrpId: GrpId,
    val copiedGrpId: GrpId,
    val origin: Origin,
) {
    sealed interface Origin {
        data object EntryReplacement : Origin

        data class ResolvingAbility(
            val cardId: ForgeCardId,
            val rootId: Int,
        ) : Origin
    }

    companion object {
        fun capture(
            card: Card,
            cards: CardRepository,
            printing: Int? = null,
        ): PermanentCopy? {
            if (!card.isCloned || card.isFaceDown || card.gamePieceType != GamePieceType.CARD) return null
            // Forge implements some entry modes by cloning the current card onto itself.
            // Those modes can modify a real copy but do not provide its definition or provenance.
            val (timestamp, layer) =
                card.cloneStates.entries
                    .asSequence()
                    .filterNot { (_, layer) ->
                        layer.origin.id == card.id && (layer.source as? SpellAbility)?.isReplacementAbility == true
                    }.maxByOrNull { it.key } ?: return null
            val source =
                (layer.source as? SpellAbility)?.takeIf {
                    it.api == ApiType.Clone && !it.hasParam("KeepName") && !it.hasParam("NewName")
                } ?: return null
            val origin = copyOrigin(card, source) ?: return null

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
            return PermanentCopy(timestamp, GrpId(originalGrpId), GrpId(copiedGrpId), origin)
        }

        private fun copyOrigin(
            card: Card,
            source: SpellAbility,
        ): Origin? {
            val root = source.rootAbility
            val replacement = root.replacementEffect
            return when {
                replacement != null ->
                    Origin.EntryReplacement.takeIf {
                        replacement.mode == ReplacementType.Moved &&
                            replacement.getParam("Destination") == ZoneType.Battlefield.name &&
                            replacement.hostCard.id == card.id
                    }
                root.isActivatedAbility || root.trigger?.isStatic == false ->
                    Origin.ResolvingAbility(ForgeCardId(root.hostCard.id), root.id)
                else -> null
            }
        }
    }
}

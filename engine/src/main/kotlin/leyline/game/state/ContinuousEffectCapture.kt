package leyline.game.state

import forge.card.CardChangedType
import forge.card.CardType.CoreType
import forge.game.ContinuousEffectObserver.Application
import forge.game.ContinuousEffectObserver.EndCondition
import forge.game.ContinuousEffectObserver.Kind
import forge.game.Game
import forge.game.ability.ApiType
import forge.game.card.Card
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.game.state.SourcedContinuousLayer.Layer
import wotc.mtgo.gre.external.messaging.Messages.CardType

/** Retains only source observations for layers Forge still holds on their original targets. */
internal class ContinuousEffectCapture(
    private val bridge: GameBridge,
    private val game: Game,
) {
    private val applications = linkedMapOf<SourcedContinuousLayer.Key, SourcedContinuousLayer>()

    fun record(application: Application) {
        val target = application.target()
        val cause = application.cause()
        if (application.kind() == Kind.ANIMATION && (cause.api != ApiType.Animate || cause.isCrew)) return
        val resolving = game.stack.resolvingAbility ?: return
        val source = resolving.hostCard
        val sourceId = ForgeCardId(source.id)
        val ability = resolving.takeUnless { it.isSpell }
        val sourceFacts =
            SourcedContinuousLayer.Source(
                card = sourceId,
                originalInstanceId = bridge.peekInstanceId(sourceId),
                resolvingAbilityId = ability?.id,
                abilityGrpId = ability?.let { bridge.resolveAbilityIdentity(source, it) }?.abilityGrpId?.let(::GrpId),
                keepsTargetWhileTapped = ability != null && application.endCondition() == EndCondition.WHILE_SOURCE_TAPPED,
            )
        val timestamp = application.timestamp()
        val setPt = target.setPTTable.get(timestamp, 0L)
        val hasType = target.hasChangedCardTypes(timestamp, 0L)
        // A lone Forge type contribution belongs to this timestamp. Its operands can distinguish
        // the separate card type and subtype rows of a temporary artifact animation.
        val typeChange = if (hasType) target.changedCardTypes.singleOrNull() as? CardChangedType else null
        val addedType = typeChange?.addType()
        val artifactCreature =
            application.endCondition() in setOf(EndCondition.END_OF_TURN, EndCondition.WHILE_SOURCE_TAPPED) &&
                target.type.coreTypes.toSet() == setOf(CoreType.Artifact, CoreType.Creature) &&
                addedType?.coreTypes?.isNotEmpty() == true
        val temporaryCardTypes = if (artifactCreature) listOf(CardType.Artifact_a80b.number, CardType.Creature.number) else emptyList()
        val layers =
            buildList {
                if (hasType) add(Layer.Type)
                if (artifactCreature && addedType.subtypes.isNotEmpty()) add(Layer.Subtype)
                if (setPt?.left != null) add(Layer.Power)
                if (setPt?.right != null) add(Layer.Toughness)
                if (target.hasTemporaryController(timestamp)) add(Layer.Controller)
            }
        for (layer in layers) {
            val key = SourcedContinuousLayer.Key(ForgeCardId(target.id), target.gameTimestamp, timestamp, layer)
            applications[key] = SourcedContinuousLayer(key, sourceFacts, temporaryCardTypes.takeIf { layer == Layer.Type }.orEmpty())
        }
    }

    fun activeLayers(battlefield: List<Card>): List<SourcedContinuousLayer> {
        if (applications.isEmpty()) return emptyList()
        val current = battlefield.associateBy { it.id }
        applications.keys.removeIf { !isActive(it, current[it.target.value]) }
        return applications.values.toList()
    }

    private fun isActive(
        key: SourcedContinuousLayer.Key,
        target: Card?,
    ): Boolean {
        if (target == null || target.gameTimestamp != key.incarnation) return false
        return when (key.layer) {
            Layer.Type, Layer.Subtype -> target.hasChangedCardTypes(key.timestamp, 0L)
            Layer.Controller -> target.hasTemporaryController(key.timestamp)
            Layer.Power, Layer.Toughness -> target.setPTTable.contains(key.timestamp, 0L)
        }
    }
}

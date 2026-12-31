package leyline.game.state

import forge.card.CardChangedType
import forge.card.CardType.CoreType
import forge.game.ContinuousEffectObserver.Application
import forge.game.ContinuousEffectObserver.EndCondition
import forge.game.ContinuousEffectObserver.Kind
import forge.game.Game
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.zone.ZoneType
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
        if (!isSupported(application)) return
        val target = application.target()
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
        val addsCardType = addedType?.coreTypes?.isNotEmpty() == true
        val temporaryCardTypes = if (addsCardType) listOf(CardType.Artifact_a80b.number, CardType.Creature.number) else emptyList()
        val layers =
            buildList {
                if (hasType) add(Layer.Type)
                if (addsCardType && addedType.subtypes.isNotEmpty()) add(Layer.Subtype)
                if (setPt?.left != null) add(Layer.Power)
                if (setPt?.right != null) add(Layer.Toughness)
                if (target.hasTemporaryController(timestamp)) add(Layer.Controller)
            }
        for (layer in layers) {
            val key = SourcedContinuousLayer.Key(ForgeCardId(target.id), target.gameTimestamp, timestamp, layer)
            applications[key] = SourcedContinuousLayer(key, sourceFacts, temporaryCardTypes.takeIf { layer == Layer.Type }.orEmpty())
        }
    }

    private fun isSupported(application: Application): Boolean {
        val duration = application.endCondition()
        if (application.kind() == Kind.CONTROL) return duration == EndCondition.END_OF_TURN
        val cause = application.cause()
        return cause.api == ApiType.Animate &&
            !cause.isCrew &&
            (duration == EndCondition.END_OF_TURN || duration == EndCondition.WHILE_SOURCE_TAPPED) &&
            application
                .target()
                .type.coreTypes
                .toSet() == setOf(CoreType.Artifact, CoreType.Creature)
    }

    fun activeLayers(): List<SourcedContinuousLayer> {
        if (applications.isEmpty()) return emptyList()
        // Phased-out cards retain their battlefield incarnation and can still hold an applied layer.
        val current = game.players.flatMap { it.getZone(ZoneType.Battlefield).getCards(false) }.associateBy { it.id }
        applications.keys.removeIf { !isActive(it, current[it.target.value]) }
        return applications.values.toList()
    }

    fun activeControlAuras(): List<EffectProjectionFacts.ControlAura> =
        game.staticEffects.effects.mapNotNull { effect ->
            val aura = effect.source
            if (!aura.isAura || !effect.hasParam("GainControl")) return@mapNotNull null
            val target = aura.attachedTo ?: return@mapNotNull null
            if (target !in effect.affectedCards || !target.hasTemporaryController(effect.timestamp)) return@mapNotNull null
            EffectProjectionFacts.ControlAura(ForgeCardId(aura.id), ForgeCardId(target.id), effect.timestamp, target.gameTimestamp)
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

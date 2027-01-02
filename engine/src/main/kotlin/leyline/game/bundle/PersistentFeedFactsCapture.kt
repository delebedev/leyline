package leyline.game.bundle

import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardLists
import forge.game.trigger.WrappedAbility
import forge.game.zone.ZoneType
import leyline.bridge.types.ForgeCardId
import leyline.game.mapping.ProjectionCardReferences
import leyline.game.mapping.StateProjectionEnvironment
import leyline.game.mapping.ZoneIds
import leyline.game.snapshot.GsmSnapshot
import leyline.game.state.GameBridge
import leyline.game.state.PersistentFeedFacts
import leyline.game.state.PromptProjectionFacts

/** Shell-only materializer for time-sensitive persistent-feed observations. */
object PersistentFeedFactsCapture {
    fun capture(
        snapshot: GsmSnapshot,
        promptFacts: PromptProjectionFacts,
        bridge: GameBridge,
        environment: StateProjectionEnvironment,
    ): PersistentFeedFacts =
        PersistentFeedFacts(
            combatQualifications =
                CombatQualificationFactsCapture.scan(
                    snapshot,
                    bridge,
                    environment.cardReferences,
                ),
            collectEvidence = collectEvidence(promptFacts, bridge, environment),
            endStepTokenSources = endStepTokenSources(snapshot, bridge),
            exilePlayPermissions = exilePlayPermissions(snapshot, bridge, environment.cardReferences),
            returningExiles = returningExiles(snapshot, bridge),
            landPlayPermissions = landPlayPermissions(bridge, environment.cardReferences),
            pendingTriggerParents = pendingTriggerParents(bridge),
        )

    private fun collectEvidence(
        promptFacts: PromptProjectionFacts,
        bridge: GameBridge,
        environment: StateProjectionEnvironment,
    ): List<PersistentFeedFacts.CollectEvidenceDisplay> =
        promptFacts.collectEvidenceCosts.mapNotNull { fact ->
            val source = bridge.findCard(fact.context.sourceForgeCardId) ?: return@mapNotNull null
            val controller = source.controller ?: return@mapNotNull null
            val abilityGrpId = environment.cardReferences.collectEvidenceAbilityGrpId(source.name)
            if (abilityGrpId == 0) return@mapNotNull null
            PersistentFeedFacts.CollectEvidenceDisplay(
                key = fact.key,
                sourceForgeCardId = fact.context.sourceForgeCardId,
                threshold = fact.context.threshold,
                graveyardManaValue = CardLists.getTotalCMC(controller.getCardsIn(ZoneType.Graveyard)),
                abilityGrpId = abilityGrpId,
            )
        }

    private fun endStepTokenSources(
        snapshot: GsmSnapshot,
        bridge: GameBridge,
    ): List<PersistentFeedFacts.EndStepTokenSource> =
        snapshot.objects.values
            .filter { it.isOnBattlefield && it.endOfTurnLeavePlay }
            .map { token ->
                val source =
                    bridge
                        .findCard(token.forgeCardId)
                        ?.tokenSpawningAbility
                        ?.hostCard
                        ?.let { ForgeCardId(it.id) }
                PersistentFeedFacts.EndStepTokenSource(token.forgeCardId, source)
            }

    private fun returningExiles(
        snapshot: GsmSnapshot,
        bridge: GameBridge,
    ): List<PersistentFeedFacts.ReturningExile> {
        val exiledCards =
            snapshot.zones[ZoneIds.EXILE]
                ?.contents
                .orEmpty()
                .toSet()
        if (exiledCards.isEmpty()) return emptyList()
        val untilHostLeaves =
            snapshot.objects.values
                .filter { it.isOnBattlefield }
                .flatMap { host ->
                    bridge
                        .findCard(host.forgeCardId)
                        ?.untilLeavesBattlefield
                        .orEmpty()
                        .mapNotNull { exiled ->
                            val exiledId = ForgeCardId(exiled.id)
                            if (exiledId in exiledCards) PersistentFeedFacts.ReturningExile(host.forgeCardId, exiledId) else null
                        }
                }
        return untilHostLeaves + delayedExileReturns(bridge, exiledCards)
    }

    /** Read registered Forge returns independently of the client trigger-holder visual policy. */
    private fun delayedExileReturns(
        bridge: GameBridge,
        exiledCards: Set<ForgeCardId>,
    ): List<PersistentFeedFacts.ReturningExile> =
        bridge.getGame()?.triggerHandler?.delayedTriggersSnapshot.orEmpty().flatMap { trigger ->
            val host = trigger.spawningAbility?.hostCard ?: return@flatMap emptyList()
            val returnsRememberedCard =
                generateSequence(trigger.overridingAbility) { it.subAbility }.any { ability ->
                    ability.api == ApiType.ChangeZone &&
                        ability.getParam("Destination") == "Battlefield" &&
                        ability.getParam("Origin")?.let { ZoneType.Exile in ZoneType.listValueOf(it) } == true &&
                        ability.getParam("Defined") in listOf("DelayTriggerRememberedLKI", "DelayTriggerRemembered")
                }
            if (!returnsRememberedCard) return@flatMap emptyList()
            val sourceId = ForgeCardId((host.effectSource ?: host).id)
            trigger.triggerRemembered.filterIsInstance<Card>().mapNotNull { remembered ->
                val affectedId = ForgeCardId(remembered.id)
                val current = bridge.findCard(affectedId)
                if (affectedId in exiledCards && current != null && remembered.equalsWithGameTimestamp(current)) {
                    PersistentFeedFacts.ReturningExile(sourceId, affectedId)
                } else {
                    null
                }
            }
        }

    private fun exilePlayPermissions(
        snapshot: GsmSnapshot,
        bridge: GameBridge,
        references: ProjectionCardReferences,
    ): List<PersistentFeedFacts.ExilePlayPermission> =
        snapshot.zones[ZoneIds.EXILE]?.contents.orEmpty().flatMap { affectedId ->
            val affected = bridge.findCard(affectedId) ?: return@flatMap emptyList()
            if (affected.isFaceDown) return@flatMap emptyList()
            affected.mayPlay.values.mapNotNull { permission ->
                if (!permission.grantsZonePermissions()) return@mapNotNull null
                val effect = permission.host
                val grant = effect.effectSourceAbility?.takeIf { it.api == ApiType.Effect } ?: return@mapNotNull null
                val spell = grant.rootAbility.takeIf { it.isSpell } ?: return@mapNotNull null
                val source = spell.hostCard ?: return@mapNotNull null
                val sourceGrpId = bridge.resolveGrpId(source).takeIf { it > 0 } ?: return@mapNotNull null
                val printed = source.spellAbilities.orEmpty().singleOrNull { it.isSpell && it.isIntrinsic } ?: return@mapNotNull null
                if (printed.originalMapParams != spell.originalMapParams) return@mapNotNull null
                val grantGrpId = references.soleSpellEffectAbilityGrpId(sourceGrpId) ?: return@mapNotNull null
                PersistentFeedFacts.ExilePlayPermission(
                    effectForgeId = ForgeCardId(effect.id),
                    sourceForgeId = ForgeCardId(source.id),
                    affectedForgeId = affectedId,
                    sourceGrpId = sourceGrpId,
                    grantGrpId = grantGrpId,
                )
            }
        }

    private fun landPlayPermissions(
        bridge: GameBridge,
        references: ProjectionCardReferences,
    ): List<PersistentFeedFacts.LandPlayPermission> =
        bridge
            .getGame()
            ?.staticEffects
            ?.effects
            ?.asSequence()
            .orEmpty()
            .filter { it.getParam("AdjustLandPlays") == "1" && it.affectedPlayers.isNotEmpty() }
            .sortedBy { it.source.id }
            .flatMap { applied ->
                val effect = applied.source
                val grant =
                    effect.effectSourceAbility?.takeIf {
                        it.api == ApiType.Effect && it.getParamOrDefault("Duration", "EndOfTurn") == "EndOfTurn"
                    } ?: return@flatMap emptyList()
                val root = grant.rootAbility
                val source = root.hostCard
                val sourceId = ForgeCardId(source.id)
                val grpId =
                    when {
                        root.isSpell -> references.additionalLandSpellEffectGrpId(bridge.resolveGrpId(source))
                        root.isTrigger -> bridge.resolveAbilityIdentity(source, root)?.abilityGrpId
                        else -> null
                    } ?: return@flatMap emptyList()
                val live = if (root.isTrigger) bridge.findCard(sourceId) else null
                applied.affectedPlayers.mapNotNull { player ->
                    val seat = bridge.seatOf(player) ?: return@mapNotNull null
                    PersistentFeedFacts.LandPlayPermission(
                        effectForgeId = ForgeCardId(effect.id),
                        sourceForgeId = sourceId,
                        seat = seat,
                        grantGrpId = grpId,
                        triggerRootId = root.id.takeIf { root.isTrigger },
                        sourceStillOnBattlefield = live != null && live.isInPlay && source.equalsWithGameTimestamp(live),
                    )
                }
            }.toList()

    /** Effect cards point to the executed ability inside Forge's stack wrapper. */
    private fun pendingTriggerParents(bridge: GameBridge): Map<Int, ForgeCardId?> {
        val stack = bridge.getGame()?.stack ?: return emptyMap()
        return (stack.map { it.spellAbility } + stack.resolvingAbility)
            .filterIsInstance<WrappedAbility>()
            .associate { wrapper ->
                val root = wrapper.wrappedAbility.rootAbility
                val source = root.hostCard
                val fid = ForgeCardId(source.id)
                val live = bridge.findCard(fid)
                root.id to fid.takeIf { live != null && live.isInPlay && source.equalsWithGameTimestamp(live) }
            }
    }
}

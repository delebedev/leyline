package leyline.bridge.coord

import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.combat.AttackConstraints
import forge.game.keyword.Keyword
import forge.game.phase.PhaseType
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbilityMustAttack
import forge.game.trigger.Trigger
import forge.game.trigger.TriggerType
import forge.game.zone.ZoneType
import leyline.bridge.ActionAvailability
import leyline.bridge.Affordability
import leyline.bridge.PriorityActionCandidates
import leyline.game.bundle.AttackRequirements

/** Per seat, on the engine thread. Observe every window, including the stack before an end-step return. */
internal class StepPriority {
    private var endTurn = -1
    private var endTimestamp = -1L

    fun reason(
        player: Player,
        candidates: PriorityActionCandidates,
        hasAction: Boolean,
    ): SmartStop? {
        val game = player.game
        val handler = game.phaseHandler
        val active = handler.playerTurn ?: return null
        val ownTurn = handler.isPlayerTurn(player)
        val endStep = ownTurn && handler.phase == PhaseType.END_OF_TURN
        val since = endTimestamp.takeIf { endTurn == handler.turn }
        endTurn = if (endStep) handler.turn else -1
        // Keep the baseline across nested ETB triggers until the stack finally clears.
        if (endStep && (since == null || game.stack.isEmpty)) endTimestamp = game.timestamp
        if (!game.stack.isEmpty || !hasAction) return null
        return when {
            endStep && since != null -> endStepReason(player, candidates, since)
            ownTurn && handler.phase == PhaseType.COMBAT_BEGIN ->
                SmartStop.BEFORE_REQUIRED_ATTACK.takeIf { canSaveAttacker(player, candidates) }
            ownTurn && handler.phase == PhaseType.UPKEEP ->
                SmartStop.BEFORE_DRAW_LOSS.takeIf {
                    player.opponents.any { opponent ->
                        opponent.getCardsIn(ZoneType.Battlefield).any { card ->
                            card.triggers.any { it.penalizesDraw(player) } && candidates.canAffect(player, card)
                        }
                    }
                }
            handler.phase.isMain && player.isOpponentOf(active) ->
                beforeTrigger(player, candidates, handler.activePlayers)
            else -> null
        }
    }

    private fun beforeTrigger(
        player: Player,
        candidates: PriorityActionCandidates,
        activePlayers: Iterable<Player>,
    ): SmartStop? {
        val combat = player.game.phaseHandler.phase == PhaseType.MAIN1
        val next = if (combat) PhaseType.COMBAT_BEGIN else PhaseType.END_OF_TURN
        val reason = if (combat) SmartStop.BEFORE_COMBAT_TRIGGER else SmartStop.BEFORE_END_TRIGGER
        return reason.takeIf {
            activePlayers.any { active ->
                active.getCardsIn(ZoneType.Battlefield).any { card ->
                    card.triggers.any { it.startsStep(active, next) } && candidates.canAffect(player, card)
                }
            }
        }
    }

    private fun canSaveAttacker(
        player: Player,
        candidates: PriorityActionCandidates,
    ): Boolean {
        val combat = player.game.combat ?: return false
        // The declaration's cached constraints can predate a token made at the beginning of combat.
        val creatures = player.creaturesInPlay
        if (creatures.none { it.isGoaded || StaticAbilityMustAttack.entitiesMustAttack(it).isNotEmpty() }) return false
        val requirements = AttackRequirements(AttackConstraints(combat), emptyMap())
        return creatures.any { requirements.mustAttack(it) && candidates.canAffect(player, it, beforeAttack = true) }
    }

    private fun endStepReason(
        player: Player,
        candidates: PriorityActionCandidates,
        since: Long,
    ): SmartStop? {
        if (candidates.all.any { entry ->
                entry.card.gameTimestamp > since &&
                    entry.card.isInZone(ZoneType.Battlefield) &&
                    entry.activations.any { ActionAvailability.canExecute(it, player) }
            }
        ) {
            return SmartStop.END_STEP_ACTIVATION
        }
        return SmartStop.END_STEP_REMOVAL.takeIf {
            player.opponents.any { opponent ->
                opponent.getCardsIn(ZoneType.Battlefield).any { card ->
                    card.gameTimestamp > since && candidates.canAffect(player, card)
                }
            }
        }
    }

    private fun Trigger.live(): Boolean = !isSuppressed && zonesCheck(hostCard.zone) && requirementsCheck(hostCard.game)

    private fun Trigger.startsStep(
        active: Player,
        step: PhaseType,
    ): Boolean =
        mode == TriggerType.Phase &&
            getParam("Phase") == step.nameForScripts &&
            matchesValidParam("ValidPlayer", active) &&
            live()

    // Restrict this to a draw by an opponent without inspecting the card about to be drawn.
    private fun Trigger.penalizesDraw(player: Player): Boolean =
        mode == TriggerType.Drawn &&
            getParam("ValidCard") in listOf("Card.OppCtrl", "Card.OppOwn") &&
            matchesValidParam("ValidPlayer", player) &&
            live() &&
            ensureAbility()?.let { effect ->
                effect.api in listOf(ApiType.LoseLife, ApiType.DealDamage) &&
                    effect.getParam("Defined") in listOf("TriggeredCardController", "TriggeredPlayer")
            } == true

    /** Fixed damage only. Leave variable amounts and other choices to explicit stops. */
    private fun SpellAbility.hasLethalDamage(card: Card): Boolean {
        val amount = getParam("NumDmg")?.toIntOrNull() ?: return false
        // A granted ability can have its Equipment deal the damage instead of its host.
        return AbilityUtils.getDefinedCards(hostCard, getParam("DamageSource"), this).any { source ->
            card.getExcessDamageValue(source.hasKeyword(Keyword.DEATHTOUCH)) in 1..amount
        }
    }

    private fun PriorityActionCandidates.canAffect(
        player: Player,
        card: Card,
        beforeAttack: Boolean = false,
    ): Boolean {
        fun applies(sa: SpellAbility): Boolean {
            val relevant =
                when (sa.api) {
                    ApiType.ChangeZone -> true
                    ApiType.Destroy -> !beforeAttack && card.canBeDestroyed()
                    ApiType.Pump -> !beforeAttack && card.isCreature && (sa.getParam("NumDef")?.toIntOrNull() ?: 0) <= -card.netToughness
                    ApiType.DealDamage -> !beforeAttack && card.canBeDestroyed() && sa.hasLethalDamage(card)
                    ApiType.Tap, ApiType.TapOrUntap, ApiType.Phases -> beforeAttack
                    else -> false
                }
            return relevant &&
                sa.usesTargeting() &&
                ActionAvailability.affordability(sa, player) == Affordability.Affordable &&
                sa.canTarget(card)
        }
        return all.any { it.casts.any(::applies) || it.activations.any(::applies) }
    }
}

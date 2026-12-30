package leyline.bridge.coord

import forge.game.ability.AbilityKey
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.phase.PhaseType
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbilityDisableTriggers
import forge.game.trigger.TriggerType
import forge.game.trigger.WrappedAbility
import leyline.bridge.ActionAvailability
import leyline.bridge.PriorityActionCandidates
import leyline.bridge.PriorityActionCandidates.CardCandidates

/** Engine-thread opportunities while this player's spell or ability is on top. */
internal class OwnStackPriority {
    private var offeredUntap: Int? = null

    fun reason(
        player: Player,
        candidates: PriorityActionCandidates,
    ): SmartStop? {
        val stack = player.game.stack
        val top = stack.peekAbility()
        // An unrelated trigger can resolve between untaps. Offer the tap once per pending
        // untap, and reconsider if the source becomes unavailable and then ready again.
        val untap =
            stack.firstOrNull { it.activatingPlayer == player && it.spellAbility.canReuseSource(player, candidates) }?.id
        val fresh = untap != null && untap != offeredUntap
        offeredUntap = untap
        return when {
            fresh -> SmartStop.TAP_BEFORE_UNTAP
            top.isLastChapter && candidates.forCard(top.hostCard).canUse(top.hostCard, player) -> SmartStop.FINAL_CHAPTER
            top.willSacrificeSelf() && candidates.canUseBeforeSacrifice(top.hostCard, player) -> SmartStop.USE_BEFORE_SACRIFICE
            top.canFloatMana(player, candidates) -> SmartStop.FLOAT_BEFORE_UNTAP
            top.isSpell && top.hostCard.isInstantOrSorcery && candidates.canCopy(top, player) && !top.cantBeCopied() -> SmartStop.COPY_SPELL
            else -> null
        }
    }

    private fun SpellAbility.canReuseSource(
        player: Player,
        candidates: PriorityActionCandidates,
    ): Boolean =
        isTrigger &&
            api == ApiType.Untap &&
            !usesTargeting() &&
            !hasParam("UntapUpTo") &&
            !hasParam("UntapExactly") &&
            getParamOrDefault("Defined", "Self") == "Self" &&
            candidates.forCard(hostCard).canUse(hostCard, player, tapOnly = true)

    private fun CardCandidates.canUse(
        source: Card,
        player: Player,
        tapOnly: Boolean = false,
    ): Boolean =
        card.isInPlay &&
            card.equalsWithGameTimestamp(source) &&
            (!tapOnly || card.isUntapped) &&
            (activations + manaAbilities).any {
                (!tapOnly || it.payCosts?.hasTapCost() == true) && ActionAvailability.canExecute(it, player)
            }

    private fun SpellAbility.willSacrificeSelf(): Boolean =
        this is WrappedAbility &&
            api == ApiType.Sacrifice &&
            getParamOrDefault("SacValid", "Self") == "Self" &&
            wrappedAbility.metConditions() &&
            hostCard.isInPlay &&
            hostCard.canBeSacrificedBy(this, true)

    private fun PriorityActionCandidates.canUseBeforeSacrifice(
        source: Card,
        player: Player,
    ): Boolean {
        val host = forCard(source)
        if (!host.card.equalsWithGameTimestamp(source)) return false
        return host.canUse(source, player) ||
            all.any { candidate ->
                (candidate.casts + candidate.activations + candidate.manaAbilities).any { action ->
                    val use = action.canRescue(source) || action.canSacrifice(source)
                    use && ActionAvailability.canExecute(action, player)
                }
            }
    }

    private fun SpellAbility.canRescue(source: Card): Boolean {
        if (api != ApiType.ChangeZone || !usesTargeting() || !canTarget(source)) return false
        return when (getParam("Destination")) {
            "Hand" -> true
            "Exile" ->
                subAbility?.let {
                    it.api == ApiType.DelayedTrigger || (it.api == ApiType.ChangeZone && it.getParam("Destination") == "Battlefield")
                } == true
            else -> false
        }
    }

    private fun SpellAbility.canFloatMana(
        player: Player,
        candidates: PriorityActionCandidates,
    ): Boolean {
        if (!isTrigger || player.game.phaseHandler.phase != PhaseType.END_OF_TURN) return false
        val lands =
            when {
                api == ApiType.UntapAll && getParam("ValidCards") == "Land.YouCtrl" -> "Land.YouCtrl"
                api == ApiType.Untap && hasParam("UntapUpTo") && getParam("Defined") == "You" && getParam("UntapType") == "Land" -> "Land"
                else -> return false
            }
        return candidates.all.any { candidate ->
            candidate.card.isInPlay &&
                candidate.card.isValid(lands, player, hostCard, this) &&
                candidate.manaAbilities.any { it.payCosts?.hasTapCost() == true && ActionAvailability.canExecute(it, player) }
        }
    }

    private fun PriorityActionCandidates.canCopy(
        spell: SpellAbility,
        player: Player,
    ): Boolean =
        all.any { candidate ->
            (candidate.casts + candidate.activations).any { action ->
                (action.copies(spell) || action.copiesOnEntry(spell, player)) && ActionAvailability.canExecute(action, player)
            }
        }

    private fun SpellAbility.copies(spell: SpellAbility): Boolean =
        api == ApiType.CopySpellAbility && usesTargeting() && canTargetSpellAbility(spell)

    private fun SpellAbility.copiesOnEntry(
        spell: SpellAbility,
        player: Player,
    ): Boolean =
        isSpell &&
            hostCard.isCreature &&
            hostCard.triggers.any { trigger ->
                trigger.mode == TriggerType.ChangesZone &&
                    trigger.getParam("Destination") == "Battlefield" &&
                    trigger.getParam("ValidCard") in listOf("Card.Self", "Card.Self+wasCastByYou") &&
                    !trigger.isSuppressed &&
                    !StaticAbilityDisableTriggers.disabled(
                        player.game,
                        trigger,
                        mapOf(AbilityKey.Card to hostCard, AbilityKey.Origin to "Stack", AbilityKey.Destination to "Battlefield"),
                    ) &&
                    trigger
                        .ensureAbility()
                        ?.takeIf { it.api == ApiType.CopySpellAbility }
                        ?.copy(hostCard, player, true)
                        ?.copies(spell) == true
            }
}

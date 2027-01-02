package leyline.bridge.interaction

import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.cost.CostDiscard
import forge.game.cost.CostDraw
import forge.game.cost.CostMill
import forge.game.cost.CostPart
import forge.game.cost.CostPartMana
import forge.game.cost.CostPayEnergy
import forge.game.cost.CostPayLife
import forge.game.cost.CostSacrifice
import forge.game.player.Player
import forge.game.replacement.ReplacementEffect
import forge.game.replacement.ReplacementType
import forge.game.spellability.SpellAbility
import leyline.bridge.handoff.OptionalActionPrompt
import leyline.game.mapping.PromptIds
import wotc.mtgo.gre.external.messaging.Messages.CardMechanicType

/**
 * Chooses the client's prompt for an optional action from the Forge effect or cost, the way
 * [SearchShape] chooses a search prompt: by effect shape, never by card. Each prompt's text is
 * the action's own question, so a shape is mapped only where that text stays true for every
 * card with the shape. Null sends the request without a prompt, and the client shows the ability's text.
 */
object OptionalActionPrompts {
    /** "You may <effect>": the question of an optional trigger or an optional effect of [sa]. */
    fun forEffect(sa: SpellAbility): OptionalActionPrompt? =
        when (sa.api) {
            ApiType.ChangeZone -> zoneChange(sa)
            ApiType.Mill -> if (asksYou(sa)) OptionalPromptCatalog.mill(amount(sa, "NumCards")) else null
            ApiType.Draw -> if (asksYou(sa)) OptionalPromptCatalog.draw(amount(sa, "NumCards")) else null
            ApiType.GainLife -> if (asksYou(sa)) OptionalPromptCatalog.gainLife(amount(sa, "LifeAmount")) else null
            ApiType.Discard -> OptionalPromptCatalog.discardHand().takeIf { asksYou(sa) && sa.getParam("Mode") == "Hand" }
            ApiType.PutCounter -> plusOneCountersOnSelf(sa)
            ApiType.Sacrifice ->
                OptionalPromptCatalog.sacrifice(sa.hostCard).takeIf {
                    sa.getParamOrDefault("SacValid", "Self") == "Self" &&
                        !sa.hasParam("Defined")
                }
            ApiType.CopySpellAbility -> copy(sa)
            ApiType.SetState -> transformItself(sa)
            ApiType.Dig -> OptionalPromptCatalog.exileTopCard().takeIf { isExileTopCard(sa) }
            ApiType.DigUntil -> OptionalPromptCatalog.revealFromTop().takeIf { asksYou(sa) && !sa.hasParam("NoReveal") }
            ApiType.Tap, ApiType.Untap, ApiType.TapOrUntap -> tapOrUntap(sa)
            ApiType.Repeat -> OptionalPromptCatalog.repeatProcess().takeIf { sa.hasParam("RepeatOptional") }
            else -> null
        }

    /**
     * The question of an optional replacement. Only "if you would learn, you may instead return this
     * card from your graveyard to the battlefield" has one; its text names the one card with that shape.
     */
    fun forReplacement(re: ReplacementEffect): OptionalActionPrompt? {
        val instead = re.overridingAbility ?: return null
        val returnsItself =
            instead.api == ApiType.ChangeZone &&
                instead.getParam("Defined") == "Self" &&
                instead.getParam("Origin") == "Graveyard" &&
                instead.getParam("Destination") == "Battlefield"
        return OptionalPromptCatalog.returnInsteadOfLearning().takeIf { re.mode == ReplacementType.Learn && returnsItself }
    }

    /** "Reveal that card?": the optional reveal of the one card [sa] looks at. */
    fun forReveal(
        sa: SpellAbility,
        cardToShow: Card?,
    ): OptionalActionPrompt? {
        if (cardToShow == null || sa.api != ApiType.PeekAndReveal) return null
        return OptionalPromptCatalog.revealThatCard(cardToShow).takeIf { sa.getParamOrDefault("PeekAmount", "1") == "1" }
    }

    /** Put the revealed nonland in your graveyard or leave it on top of your library. */
    fun forExplore(
        sa: SpellAbility,
        cardToShow: Card?,
    ): OptionalActionPrompt? {
        if (sa.api != ApiType.Explore || cardToShow == null || cardToShow.isLand) return null
        return OptionalActionPrompt(
            PromptIds.OPTIONAL_EXPLORE_GRAVEYARD,
            card = cardToShow,
            effectSource = sa,
            mechanicTypes = listOf(CardMechanicType.ZoneTransfer_a57f, CardMechanicType.Explore),
        )
    }

    /**
     * The question of an optional trigger. A trigger with a cost is optional because of that cost,
     * and accepting it pays the cost, so it is asked by its one cost, never by its effect.
     */
    fun forTrigger(
        sa: SpellAbility,
        payer: Player,
    ): OptionalActionPrompt? {
        val parts =
            sa.payCosts
                ?.costParts
                .orEmpty()
                .filterNot { it is CostPartMana && it.mana.isZero }
        return when {
            parts.isEmpty() -> forEffect(sa)
            parts.size == 1 -> forCost(parts[0], sa, payer)
            else -> null
        }
    }

    /** "You may <pay cost>": an optional cost [payer] pays for [sa], such as a trigger's "you may draw a card". */
    fun forCost(
        cost: CostPart,
        sa: SpellAbility,
        payer: Player,
    ): OptionalActionPrompt? {
        val n = cost.getAbilityAmount(sa)
        return when (cost) {
            // "Draw a card?" only while the payer is the one who draws.
            is CostDraw -> OptionalPromptCatalog.draw(n).takeIf { cost.getPotentialPlayers(payer, sa).toList() == listOf(payer) }
            is CostMill -> OptionalPromptCatalog.mill(n)
            is CostDiscard -> OptionalPromptCatalog.discardHand().takeIf { cost.type == "Hand" }
            is CostPartMana -> OptionalPromptCatalog.payMana().takeUnless { cost.mana.isZero }
            is CostPayLife -> OptionalPromptCatalog.payLife(n)
            is CostPayEnergy -> OptionalPromptCatalog.payEnergy(n)
            is CostSacrifice -> OptionalPromptCatalog.sacrifice(sa.hostCard).takeIf { cost.payCostFromSource() }
            else -> null
        }
    }

    private fun zoneChange(sa: SpellAbility): OptionalActionPrompt? {
        val origin = sa.getParam("Origin")
        val destination = sa.getParam("Destination")
        return when {
            origin == "Library" &&
                sa.hasParam("ChangeType") &&
                !sa.hasParam("Defined") &&
                !sa.hasParam("DefinedPlayer") &&
                !sa.usesTargeting() -> search(sa)
            origin == "Graveyard" && destination == "Hand" && sa.usesTargeting() && sa.maxTargets == 1 -> returnToHand(sa)
            sa.hasParam("Defined") && !sa.usesTargeting() -> moveDefined(sa, origin, destination)
            else -> null
        }
    }

    /** "Exile it?", "Put it into your graveyard?", "Return it to its owner's hand?": the move of the one card [sa] names. */
    private fun moveDefined(
        sa: SpellAbility,
        origin: String?,
        destination: String?,
    ): OptionalActionPrompt? {
        val card = AbilityUtils.getDefinedCards(sa.hostCard, sa.getParam("Defined"), sa).singleOrNull() ?: return null
        return when {
            destination == "Exile" && origin != "Library" -> OptionalPromptCatalog.exileIt(card)
            destination == "Graveyard" && card.owner == sa.activatingPlayer ->
                OptionalPromptCatalog.putItIntoGraveyard(card)
            origin == "Battlefield" && destination == "Hand" ->
                if (card == sa.hostCard) OptionalPromptCatalog.returnItselfToHand(card) else OptionalPromptCatalog.returnItToHand(card)
            else -> null
        }
    }

    private fun search(sa: SpellAbility): OptionalActionPrompt? {
        val one = amount(sa, "ChangeNum") == 1
        val changeType = sa.getParam("ChangeType")
        return when {
            SearchShape.isBasicLandSearch(changeType) ->
                if (one) OptionalPromptCatalog.searchBasicLand() else OptionalPromptCatalog.searchBasicLands()
            SearchShape.promptId(changeType) == PromptIds.SEARCH_CREATURE -> OptionalPromptCatalog.searchCreature().takeIf { one }
            else -> OptionalPromptCatalog.searchCard().takeIf { one }
        }
    }

    private fun returnToHand(sa: SpellAbility): OptionalActionPrompt? {
        // "from your graveyard": every target is the player's own card of one kind.
        val kinds =
            sa.targetRestrictions.validTgts
                .map { valid -> valid.substringBefore('.').takeIf { valid.substringAfter('.', "") in OWN_CARD } }
                .toSet()
        return when (kinds.singleOrNull()) {
            "Creature" -> OptionalPromptCatalog.returnCreatureToHand()
            "Card" -> OptionalPromptCatalog.returnCardToHand()
            "Artifact" -> OptionalPromptCatalog.returnArtifactToHand()
            else -> null
        }
    }

    private fun tapOrUntap(sa: SpellAbility): OptionalActionPrompt? {
        val target = oneTarget(sa) ?: return null
        val untaps =
            when (sa.api) {
                ApiType.Untap -> true
                // "Tap or untap": the question is the one that changes the target.
                ApiType.TapOrUntap -> target.isTapped
                else -> false
            }
        return if (untaps) OptionalPromptCatalog.untap(target) else OptionalPromptCatalog.tap(target)
    }

    private fun transformItself(sa: SpellAbility): OptionalActionPrompt? =
        OptionalPromptCatalog
            .transformIt(sa.hostCard)
            .takeIf { sa.getParam("Mode") == "Transform" && sa.getParam("Defined") == "Self" }

    private fun plusOneCountersOnSelf(sa: SpellAbility): OptionalActionPrompt? {
        if (sa.getParam("Defined") != "Self" || sa.getParam("CounterType") != "P1P1") return null
        return OptionalPromptCatalog.plusOneCounters(amount(sa, "CounterNum"))
    }

    private fun copy(sa: SpellAbility): OptionalActionPrompt {
        val copied =
            sa
                .takeUnless { it.usesTargeting() }
                ?.getParam("Defined")
                ?.let { AbilityUtils.getDefinedSpellAbilities(sa.hostCard, it, sa).toList() }
                .orEmpty()
        return when {
            copied.isEmpty() -> OptionalPromptCatalog.copyIt()
            copied.all { it.isSpell } -> OptionalPromptCatalog.copySpell()
            copied.none { it.isSpell } -> OptionalPromptCatalog.copyAbility()
            else -> OptionalPromptCatalog.copyIt()
        }
    }

    private fun isExileTopCard(sa: SpellAbility): Boolean =
        asksYou(sa) &&
            sa.getParam("DigNum") == "1" &&
            sa.getParam("ChangeNum") == "All" &&
            sa.getParam("DestinationZone") == "Exile"

    /** The one card [sa] targets, chosen before the question is asked. */
    private fun oneTarget(sa: SpellAbility): Card? = sa.takeIf { it.usesTargeting() && it.maxTargets == 1 }?.targetCard

    /** The effect acts on the deciding player: no target and no other defined player. */
    private fun asksYou(sa: SpellAbility): Boolean = !sa.usesTargeting() && sa.getParamOrDefault("Defined", "You") == "You"

    private fun amount(
        sa: SpellAbility,
        param: String,
    ): Int = AbilityUtils.calculateAmount(sa.hostCard, sa.getParamOrDefault(param, "1"), sa)

    /** Restrictions that keep a graveyard target the deciding player's own card. */
    private val OWN_CARD = setOf("YouCtrl", "YouOwn")
}

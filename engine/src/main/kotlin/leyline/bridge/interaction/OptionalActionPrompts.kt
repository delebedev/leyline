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
            ApiType.Mill -> if (asksYou(sa)) mill(amount(sa, "NumCards")) else null
            ApiType.Draw -> if (asksYou(sa)) draw(amount(sa, "NumCards")) else null
            ApiType.GainLife -> if (asksYou(sa)) gainLife(amount(sa, "LifeAmount")) else null
            ApiType.Discard -> prompt(PromptIds.OPTIONAL_DISCARD_HAND).takeIf { asksYou(sa) && sa.getParam("Mode") == "Hand" }
            ApiType.PutCounter -> plusOneCountersOnSelf(sa)
            ApiType.Sacrifice ->
                sacrifice(sa.hostCard).takeIf { sa.getParamOrDefault("SacValid", "Self") == "Self" && !sa.hasParam("Defined") }
            ApiType.CopySpellAbility -> copy(sa)
            ApiType.SetState -> transformItself(sa)
            ApiType.Dig -> prompt(PromptIds.OPTIONAL_EXILE_TOP_CARD).takeIf { isExileTopCard(sa) }
            ApiType.DigUntil -> prompt(PromptIds.OPTIONAL_REVEAL_FROM_TOP).takeIf { asksYou(sa) && !sa.hasParam("NoReveal") }
            ApiType.Tap, ApiType.Untap, ApiType.TapOrUntap -> tapOrUntap(sa)
            ApiType.Repeat -> prompt(PromptIds.OPTIONAL_REPEAT_PROCESS).takeIf { sa.hasParam("RepeatOptional") }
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
        return prompt(PromptIds.OPTIONAL_RETURN_INSTEAD_OF_LEARNING).takeIf { re.mode == ReplacementType.Learn && returnsItself }
    }

    /** "Reveal that card?": the optional reveal of the one card [sa] looks at. */
    fun forReveal(sa: SpellAbility): OptionalActionPrompt? {
        val looked =
            when (sa.api) {
                ApiType.PeekAndReveal -> sa.getParamOrDefault("PeekAmount", "1")
                ApiType.Dig -> sa.getParam("DigNum")
                else -> null
            }
        return prompt(PromptIds.OPTIONAL_REVEAL_THAT_CARD).takeIf { looked == "1" }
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
            is CostDraw -> draw(n).takeIf { cost.getPotentialPlayers(payer, sa).toList() == listOf(payer) }
            is CostMill -> mill(n)
            is CostDiscard -> prompt(PromptIds.OPTIONAL_DISCARD_HAND).takeIf { cost.type == "Hand" }
            is CostPartMana -> prompt(PromptIds.OPTIONAL_PAY_MANA).takeUnless { cost.mana.isZero }
            is CostPayLife -> counted(n, LIFE_PAYMENTS, PromptIds.OPTIONAL_PAY_N_LIFE)
            is CostPayEnergy -> ENERGY_PAYMENTS[n]?.let(::prompt)
            is CostSacrifice -> sacrifice(sa.hostCard).takeIf { cost.payCostFromSource() }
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
            destination == "Exile" && origin != "Library" -> OptionalActionPrompt(PromptIds.OPTIONAL_EXILE_IT, card = card)
            destination == "Graveyard" && card.owner == sa.activatingPlayer ->
                OptionalActionPrompt(PromptIds.OPTIONAL_PUT_IT_INTO_GRAVEYARD, card = card)
            origin == "Battlefield" && destination == "Hand" ->
                OptionalActionPrompt(
                    if (card == sa.hostCard) PromptIds.OPTIONAL_RETURN_ITSELF_TO_HAND else PromptIds.OPTIONAL_RETURN_IT_TO_HAND,
                    card = card,
                )
            else -> null
        }
    }

    private fun search(sa: SpellAbility): OptionalActionPrompt? {
        val one = amount(sa, "ChangeNum") == 1
        val changeType = sa.getParam("ChangeType")
        return when {
            SearchShape.isBasicLandSearch(changeType) ->
                prompt(if (one) PromptIds.OPTIONAL_SEARCH_BASIC_LAND else PromptIds.OPTIONAL_SEARCH_BASIC_LANDS)
            SearchShape.promptId(changeType) == PromptIds.SEARCH_CREATURE -> prompt(PromptIds.OPTIONAL_SEARCH_CREATURE).takeIf { one }
            else -> prompt(PromptIds.OPTIONAL_SEARCH_CARD).takeIf { one }
        }
    }

    private fun returnToHand(sa: SpellAbility): OptionalActionPrompt? {
        // "from your graveyard": every target is the player's own card of one kind.
        val kinds =
            sa.targetRestrictions.validTgts
                .map { valid -> valid.substringBefore('.').takeIf { valid.substringAfter('.', "") in OWN_CARD } }
                .toSet()
        return RETURN_TO_HAND[kinds.singleOrNull()]?.let(::prompt)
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
        return OptionalActionPrompt(if (untaps) PromptIds.OPTIONAL_UNTAP_IT else PromptIds.OPTIONAL_TAP_IT, card = target)
    }

    private fun transformItself(sa: SpellAbility): OptionalActionPrompt? =
        OptionalActionPrompt(PromptIds.OPTIONAL_TRANSFORM_IT, card = sa.hostCard)
            .takeIf { sa.getParam("Mode") == "Transform" && sa.getParam("Defined") == "Self" }

    private fun plusOneCountersOnSelf(sa: SpellAbility): OptionalActionPrompt? {
        if (sa.getParam("Defined") != "Self" || sa.getParam("CounterType") != "P1P1") return null
        val n = amount(sa, "CounterNum")
        if (n == 1) return prompt(PromptIds.OPTIONAL_PLUS_ONE_COUNTER_ON_IT)
        return OptionalActionPrompt(PromptIds.OPTIONAL_PLUS_ONE_COUNTERS_ON_IT, n)
    }

    private fun copy(sa: SpellAbility): OptionalActionPrompt {
        val copied =
            sa
                .takeUnless { it.usesTargeting() }
                ?.getParam("Defined")
                ?.let { AbilityUtils.getDefinedSpellAbilities(sa.hostCard, it, sa).toList() }
                .orEmpty()
        return prompt(
            when {
                copied.isEmpty() -> PromptIds.OPTIONAL_COPY_IT
                copied.all { it.isSpell } -> PromptIds.OPTIONAL_COPY_SPELL
                copied.none { it.isSpell } -> PromptIds.OPTIONAL_COPY_ABILITY
                else -> PromptIds.OPTIONAL_COPY_IT
            },
        )
    }

    private fun isExileTopCard(sa: SpellAbility): Boolean =
        asksYou(sa) &&
            sa.getParam("DigNum") == "1" &&
            sa.getParam("ChangeNum") == "All" &&
            sa.getParam("DestinationZone") == "Exile"

    /** The one card [sa] targets, chosen before the question is asked. */
    private fun oneTarget(sa: SpellAbility): Card? = sa.takeIf { it.usesTargeting() && it.maxTargets == 1 }?.targetCard

    private fun sacrifice(card: Card) = OptionalActionPrompt(PromptIds.OPTIONAL_SACRIFICE_IT, card = card)

    /** The effect acts on the deciding player: no target and no other defined player. */
    private fun asksYou(sa: SpellAbility): Boolean = !sa.usesTargeting() && sa.getParamOrDefault("Defined", "You") == "You"

    private fun amount(
        sa: SpellAbility,
        param: String,
    ): Int = AbilityUtils.calculateAmount(sa.hostCard, sa.getParamOrDefault(param, "1"), sa)

    private fun mill(n: Int) = counted(n, MILLS, PromptIds.OPTIONAL_MILL_N)

    private fun draw(n: Int) = counted(n, DRAWS, PromptIds.OPTIONAL_DRAW_N)

    private fun gainLife(n: Int) = counted(n, LIFE_GAINS, PromptIds.OPTIONAL_GAIN_N_LIFE)

    /** The prompt whose text names [n] itself, else [plural] with [n] filled in. */
    private fun counted(
        n: Int,
        fixed: Map<Int, Int>,
        plural: Int,
    ): OptionalActionPrompt? =
        when {
            n < 1 -> null
            else -> fixed[n]?.let(::prompt) ?: OptionalActionPrompt(plural, n)
        }

    private fun prompt(id: Int) = OptionalActionPrompt(id)

    private val MILLS =
        mapOf(
            1 to PromptIds.OPTIONAL_MILL_1,
            2 to PromptIds.OPTIONAL_MILL_2,
            3 to PromptIds.OPTIONAL_MILL_3,
            4 to PromptIds.OPTIONAL_MILL_4,
        )
    private val DRAWS = mapOf(1 to PromptIds.OPTIONAL_DRAW_1, 2 to PromptIds.OPTIONAL_DRAW_2)
    private val LIFE_GAINS =
        mapOf(1 to PromptIds.OPTIONAL_GAIN_1_LIFE, 2 to PromptIds.OPTIONAL_GAIN_2_LIFE, 3 to PromptIds.OPTIONAL_GAIN_3_LIFE)
    private val LIFE_PAYMENTS =
        mapOf(1 to PromptIds.OPTIONAL_PAY_1_LIFE, 2 to PromptIds.OPTIONAL_PAY_2_LIFE, 3 to PromptIds.OPTIONAL_PAY_3_LIFE)
    private val ENERGY_PAYMENTS = mapOf(1 to PromptIds.OPTIONAL_PAY_1_ENERGY, 2 to PromptIds.OPTIONAL_PAY_2_ENERGY)

    /** "Return target <kind> card from your graveyard to your hand?" by the target's card type. */
    private val RETURN_TO_HAND =
        mapOf(
            "Creature" to PromptIds.OPTIONAL_RETURN_CREATURE_TO_HAND,
            "Card" to PromptIds.OPTIONAL_RETURN_CARD_TO_HAND,
            "Artifact" to PromptIds.OPTIONAL_RETURN_ARTIFACT_TO_HAND,
        )

    /** Restrictions that keep a graveyard target the deciding player's own card. */
    private val OWN_CARD = setOf("YouCtrl", "YouOwn")
}

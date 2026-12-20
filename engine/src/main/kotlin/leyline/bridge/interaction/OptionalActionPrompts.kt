package leyline.bridge.interaction

import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.cost.CostDraw
import forge.game.cost.CostMill
import forge.game.cost.CostPart
import forge.game.cost.CostPayEnergy
import forge.game.cost.CostPayLife
import forge.game.cost.CostSacrifice
import forge.game.spellability.SpellAbility
import leyline.bridge.handoff.OptionalActionPrompt
import leyline.game.mapping.PromptIds

/**
 * Chooses the client's prompt for an optional action from the Forge effect or cost, the way
 * [SearchShape] chooses a search prompt: by effect shape, never by card. Each prompt's text is
 * the action's own question, so a shape is mapped only where that text stays true for every
 * card with the shape. Null leaves the request on the placeholder [PromptIds.OPTIONAL_ACTION].
 */
object OptionalActionPrompts {
    /** "You may <effect>": the question of an optional trigger or an optional effect of [sa]. */
    fun forEffect(sa: SpellAbility): OptionalActionPrompt? =
        when (sa.api) {
            ApiType.ChangeZone -> zoneChange(sa)
            ApiType.Mill -> if (asksYou(sa)) mill(amount(sa, "NumCards")) else null
            ApiType.Draw -> if (asksYou(sa)) draw(amount(sa, "NumCards")) else null
            ApiType.GainLife -> if (asksYou(sa)) gainLife(amount(sa, "LifeAmount")) else null
            ApiType.PutCounter -> plusOneCountersOnSelf(sa)
            ApiType.Sacrifice ->
                sacrifice(sa.hostCard).takeIf { sa.getParamOrDefault("SacValid", "Self") == "Self" && !sa.hasParam("Defined") }
            ApiType.CopySpellAbility -> copy(sa)
            ApiType.Dig -> prompt(EXILE_TOP_CARD).takeIf { isExileTopCard(sa) }
            ApiType.DigUntil -> prompt(REVEAL_FROM_TOP).takeIf { asksYou(sa) && !sa.hasParam("NoReveal") }
            ApiType.Tap -> oneTarget(sa)?.let { OptionalActionPrompt(TAP_IT, card = it) }
            ApiType.Untap -> oneTarget(sa)?.let { OptionalActionPrompt(UNTAP_IT, card = it) }
            // "Tap or untap": the question is the one that changes the target.
            ApiType.TapOrUntap -> oneTarget(sa)?.let { OptionalActionPrompt(if (it.isTapped) UNTAP_IT else TAP_IT, card = it) }
            else -> null
        }

    /** "Reveal that card?": the optional reveal of the one card [sa] looks at. */
    fun forReveal(sa: SpellAbility): OptionalActionPrompt? {
        val looked =
            when (sa.api) {
                ApiType.PeekAndReveal -> sa.getParamOrDefault("PeekAmount", "1")
                ApiType.Dig -> sa.getParam("DigNum")
                else -> null
            }
        return prompt(REVEAL_THAT_CARD).takeIf { looked == "1" }
    }

    /** "You may <pay cost>": an optional cost of [sa] such as a trigger's "you may draw a card". */
    fun forCost(
        cost: CostPart,
        sa: SpellAbility,
    ): OptionalActionPrompt? {
        val n = cost.getAbilityAmount(sa)
        return when (cost) {
            is CostDraw -> draw(n)
            is CostMill -> mill(n)
            is CostPayLife -> counted(n, LIFE_PAYMENTS, PAY_N_LIFE)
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
            else -> null
        }
    }

    private fun search(sa: SpellAbility): OptionalActionPrompt? {
        val one = amount(sa, "ChangeNum") == 1
        return when (SearchShape.promptId(sa.getParam("ChangeType"))) {
            PromptIds.SEARCH_BASIC_LAND -> prompt(if (one) SEARCH_BASIC_LAND else SEARCH_BASIC_LANDS)
            PromptIds.SEARCH_CREATURE -> prompt(SEARCH_CREATURE).takeIf { one }
            else -> prompt(SEARCH_CARD).takeIf { one }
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

    private fun plusOneCountersOnSelf(sa: SpellAbility): OptionalActionPrompt? {
        if (sa.getParam("Defined") != "Self" || sa.getParam("CounterType") != "P1P1") return null
        val n = amount(sa, "CounterNum")
        return if (n == 1) prompt(PUT_PLUS_ONE_COUNTER_ON_IT) else OptionalActionPrompt(PUT_N_PLUS_ONE_COUNTERS_ON_IT, n)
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
                copied.isEmpty() -> COPY_IT
                copied.all { it.isSpell } -> COPY_THAT_SPELL
                copied.none { it.isSpell } -> COPY_THAT_ABILITY
                else -> COPY_IT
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

    private fun sacrifice(card: Card) = OptionalActionPrompt(SACRIFICE_IT, card = card)

    /** The effect acts on the deciding player: no target and no other defined player. */
    private fun asksYou(sa: SpellAbility): Boolean = !sa.usesTargeting() && sa.getParamOrDefault("Defined", "You") == "You"

    private fun amount(
        sa: SpellAbility,
        param: String,
    ): Int = AbilityUtils.calculateAmount(sa.hostCard, sa.getParamOrDefault(param, "1"), sa)

    private fun mill(n: Int) = counted(n, MILLS, MILL_N)

    private fun draw(n: Int) = counted(n, DRAWS, DRAW_N)

    private fun gainLife(n: Int) = counted(n, LIFE_GAINS, GAIN_N_LIFE)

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

    // The client's prompt table: each id with the question it reads.
    private const val SEARCH_BASIC_LAND = 1250 // "Search your library for a basic land card?"
    private const val SEARCH_BASIC_LANDS = 1235 // "Search your library for basic land cards?"
    private const val SEARCH_CREATURE = 2545 // "Search your library for a creature card?"
    private const val SEARCH_CARD = 11038 // "Search your library for a card?"
    private const val MILL_N = 14697 // "Mill {2, Number} cards?" (plural form)
    private const val DRAW_N = 6356 // "Draw {2, Number} cards?" (plural form)
    private const val GAIN_N_LIFE = 13172 // "Gain {2, Number} life?"
    private const val PAY_N_LIFE = 8167 // "Pay {2, Number} life?"
    private const val PUT_PLUS_ONE_COUNTER_ON_IT = 1402 // "Put a +1/+1 counter on {1, CardId}?"
    private const val PUT_N_PLUS_ONE_COUNTERS_ON_IT = 6378 // "Put {2, Number} +1/+1 counters on {1, CardId}?"
    private const val SACRIFICE_IT = 12211 // "Sacrifice {2, CardId}?"
    private const val COPY_THAT_SPELL = 1215 // "Copy that spell?"
    private const val COPY_THAT_ABILITY = 15175 // "Copy that ability?"
    private const val COPY_IT = 9117 // "Copy it?"
    private const val EXILE_TOP_CARD = 13207 // "Exile the top card of your library?"
    private const val REVEAL_FROM_TOP = 13399 // "Reveal cards from the top of your library?"
    private const val REVEAL_THAT_CARD = 3893 // "Reveal that card?"
    private const val TAP_IT = 13947 // "Tap {2, CardId}?"
    private const val UNTAP_IT = 11874 // "Untap {2, CardId}?"

    /** "Mill a card?", "Mill two cards?", "Mill three cards?", "Mill four cards?" */
    private val MILLS = mapOf(1 to 8891, 2 to 6030, 3 to 6031, 4 to 9114)

    /** "Draw a card?", "Draw two cards?" */
    private val DRAWS = mapOf(1 to 1001, 2 to 2447)

    /** "Gain 1 life?", "Gain 2 life?", "Gain 3 life?" */
    private val LIFE_GAINS = mapOf(1 to 1056, 2 to 1191, 3 to 1955)

    /** "Pay 1 life?", "Pay 2 life?", "Pay 3 life?" */
    private val LIFE_PAYMENTS = mapOf(1 to 3003, 2 to 2233, 3 to 2248)

    /** "Pay {E}?", "Pay {E}{E}?" */
    private val ENERGY_PAYMENTS = mapOf(1 to 1151, 2 to 1150)

    /** "Return target <kind> card from your graveyard to your hand?" by the target's card type. */
    private val RETURN_TO_HAND = mapOf("Creature" to 1063, "Card" to 1355, "Artifact" to 1860)

    /** Restrictions that keep a graveyard target the deciding player's own card. */
    private val OWN_CARD = setOf("YouCtrl", "YouOwn")
}

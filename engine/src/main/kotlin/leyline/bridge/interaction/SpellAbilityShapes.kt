package leyline.bridge.interaction

import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.player.Player
import forge.game.spellability.AlternativeCost
import forge.game.spellability.SpellAbility

object SpellAbilityShapes {
    /** The effect lets a player cast a card without paying its mana cost. */
    fun grantsFreeCast(sa: SpellAbility): Boolean = sa.api == ApiType.Play && sa.hasParam("WithoutManaCost")

    fun isParadigmCopyCast(sa: SpellAbility?): Boolean =
        sa?.isCastFromPlayEffect == true && sa.hasParam("WithoutManaCost") && isParadigmCopyCard(sa.hostCard)

    fun isParadigmCopyCard(card: Card?): Boolean = card?.isToken == true && card.copiedPermanent?.hasKeyword("Paradigm") == true

    /**
     * Whether the resolving [sa] shows cards to [viewer] alone. Forge tells a player about a look and
     * about a public reveal through the same call, so the effect itself has to say which one it is.
     */
    fun isPrivateLook(
        sa: SpellAbility?,
        viewer: Player,
    ): Boolean {
        val ability = (sa as? forge.game.trigger.WrappedAbility)?.wrappedAbility ?: sa
        return isPrivateHandLook(ability) || looksInChain(ability, viewer)
    }

    /** Whether an earlier step of the effect that asks [sa] was a look at a hand, for the asking player alone. */
    fun followsPrivateHandLook(sa: SpellAbility): Boolean = generateSequence(sa.rootAbility) { it.subAbility }.any(::isPrivateHandLook)

    private fun looksInChain(
        ability: SpellAbility?,
        viewer: Player,
    ): Boolean {
        if (ability == null) return false
        return lookingPlayer(ability) == viewer ||
            looksInChain(ability.subAbility, viewer) ||
            ability.additionalAbilities.values.any { looksInChain(it, viewer) }
    }

    private fun lookingPlayer(ability: SpellAbility): Player? =
        when (ability.api) {
            ApiType.LookAt -> ability.activatingPlayer
            ApiType.PeekAndReveal -> ability.activatingPlayer.takeIf { ability.hasParam("NoReveal") }
            ApiType.Dig ->
                if (ability.hasParam("ForceReveal")) {
                    AbilityUtils.getDefinedPlayers(ability.hostCard, ability.getParam("ForceReveal"), ability).firstOrNull()
                } else {
                    ability.activatingPlayer.takeIf { ability.hasParam("ForceRevealToController") || ability.hasParam("WithMayLook") }
                }
            else -> null
        }

    fun isPrivateHandLook(sa: SpellAbility?): Boolean {
        val ability = (sa as? forge.game.trigger.WrappedAbility)?.wrappedAbility ?: sa
        if (ability == null) return false
        if (ability.api == ApiType.RevealHand && ability.hasParam("Look")) return true
        // A hand-to-exile choice is private only when the card text looks instead of revealing:
        // Deep-Cavern Bat looks at the hand, Tidehollow Sculler reveals it with the same parameters.
        return ability.api == ApiType.ChangeZone &&
            ability.hasParamValue("Origin", "Hand") &&
            ability.hasParamValue("Destination", "Exile") &&
            ability.hasParamValue("Chooser", "You") &&
            ability.hostCard.oracleText.contains("look at", ignoreCase = true)
    }

    /**
     * A play effect whose candidates are cards an earlier step of the same ability identified
     * (Svella, Ice Shaper's top four): cards it defines as remembered, imprinted or chosen, or
     * valid cards where every alternative is narrowed to remembered or imprinted cards.
     * Any other selector, such as a whole-zone filter or the unseen top of a library, is not one.
     */
    fun playsCardsItIdentified(sa: SpellAbility?): Boolean {
        if (sa?.api != ApiType.Play) return false
        val defined = sa.getParam("Defined")
        if (defined != null) return defined.substringBefore('.') in IDENTIFIED_DEFINED
        val valid = sa.getParam("Valid") ?: return false
        return valid.split(',').all(IDENTIFIED_VALID::containsMatchIn)
    }

    private val IDENTIFIED_DEFINED =
        setOf("Remembered", "RememberedLKI", "DelayTriggerRemembered", "Imprinted", "ChosenCard")

    private val IDENTIFIED_VALID = Regex("""\bIs(Remembered|Imprinted)\b""")

    fun usesCostOnlyCastingOption(sa: SpellAbility?): Boolean =
        (sa?.alternativeCost ?: sa?.rootAbility?.alternativeCost) in
            setOf(AlternativeCost.Warp, AlternativeCost.Foretold, AlternativeCost.Evoke)

    /**
     * A zone change treated as a library search when its candidates are library cards. Forge has no
     * default origin, so an absent Origin keeps this rule rather than narrowing it.
     * [isLibraryChoiceWithoutSearch] is the one exception.
     */
    fun isLibrarySearch(sa: SpellAbility?): Boolean = sa?.api == ApiType.ChangeZone && !isLibraryChoiceWithoutSearch(sa)

    /**
     * A library search whose one choice also covers the same player's hand or graveyard (Memoricide).
     * Forge offers every origin's candidates together, so they form a single search, not separate steps.
     */
    fun isMultiZoneLibrarySearch(sa: SpellAbility?): Boolean {
        if (sa == null || !isLibrarySearch(sa)) return false
        val origins = sa.paramTokens("Origin").map { it.lowercase() }.toSet()
        return "library" in origins && origins.size > 1 && origins.all { it in MULTI_ZONE_SEARCH_ORIGINS }
    }

    private val MULTI_ZONE_SEARCH_ORIGINS = setOf("library", "graveyard", "hand")

    /**
     * A NoLooking choice over cards an earlier step identified (Cultivate, Elemental Teachings).
     * Every origin, including OriginAlternative, must be the library.
     */
    fun isLibraryChoiceWithoutSearch(sa: SpellAbility?): Boolean =
        sa != null &&
            sa.api == ApiType.ChangeZone &&
            sa.hasParam("NoLooking") &&
            sa.originsAreOnlyLibrary() &&
            sa.movesCardsItIdentified()

    /** The script names a defined library subset; the caller must check that this resolution revealed it. */
    fun isDefinedLibraryPick(sa: SpellAbility?): Boolean =
        sa?.api == ApiType.ChangeZone &&
            sa.hasParam("ChooseFromDefined") &&
            sa.originsAreOnlyLibrary() &&
            sa.movesCardsItIdentified()

    /**
     * The chooser's own split of revealed library cards: one onto the battlefield, the rest
     * into hand (Cultivate, Kodama's Reach, Troop of Ponies). An opponent's split (Elemental
     * Teachings) is an ordinary [isLibraryChoiceWithoutSearch].
     */
    fun isLibrarySplitToHand(sa: SpellAbility?): Boolean =
        sa != null &&
            isLibraryChoiceWithoutSearch(sa) &&
            sa.hasParamValue("Destination", "Battlefield") &&
            (sa.getParamOrDefault("ChangeNum", "1") == "1") &&
            !sa.hasParam("Chooser") &&
            sa.subAbility?.let { next -> next.api == ApiType.ChangeZone && next.hasParamValue("Destination", "Hand") } == true

    private fun SpellAbility.originsAreOnlyLibrary(): Boolean {
        val origins = paramTokens("Origin") + paramTokens("OriginAlternative")
        return origins.isNotEmpty() && origins.all { it.equals("Library", ignoreCase = true) }
    }

    /** ChangeZoneEffect reads ChooseFromDefined as the defined-cards selector when present, else Defined. */
    private fun SpellAbility.movesCardsItIdentified(): Boolean {
        val defined = getParam("ChooseFromDefined") ?: getParam("Defined")
        if (defined != null) return defined.substringBefore('.') in IDENTIFIED_DEFINED
        val changeType = getParam("ChangeType") ?: return false
        return changeType.split(',').all(IDENTIFIED_VALID::containsMatchIn)
    }

    fun isReconfigureAttach(sa: SpellAbility?): Boolean = sa?.api == ApiType.Attach && sa.getParam("PrecostDesc") == "Reconfigure"

    fun isSuspectChoice(sa: SpellAbility?): Boolean =
        sa?.api == ApiType.ChooseCard &&
            sa.paramTokens("DefinedCards").any(::isTriggeredCardsToken) &&
            sa.subAbilityChain().any { subAbility -> subAbility.suspectsChosenCard() }

    fun isHandToLibraryReorder(sa: SpellAbility?): Boolean =
        sa?.api == ApiType.ChangeZone &&
            sa.hasParamValue("Origin", "Hand") &&
            sa.hasParamValue("Destination", "Library") &&
            sa.hasParamValue("Reorder", "True")

    private fun SpellAbility.suspectsChosenCard(): Boolean =
        api == ApiType.AlterAttribute &&
            !hasParamValue("Activate", "False") &&
            paramTokens("Defined").any { it.equals("ChosenCard", ignoreCase = true) } &&
            paramTokens("Attributes").any { it.equals("Suspect", ignoreCase = true) || it.equals("Suspected", ignoreCase = true) }

    private fun SpellAbility.subAbilityChain(): Sequence<SpellAbility> = generateSequence(subAbility) { it.subAbility }

    private fun isTriggeredCardsToken(token: String): Boolean =
        token.equals("TriggeredCards", ignoreCase = true) || token.startsWith("TriggeredCards.", ignoreCase = true)

    private fun SpellAbility.paramTokens(name: String): Set<String> =
        if (!hasParam(name)) {
            emptySet()
        } else {
            getParam(name)
                .split(',', ' ', ';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
        }

    private fun SpellAbility.hasParamValue(
        name: String,
        value: String,
    ): Boolean = hasParam(name) && getParam(name).equals(value, ignoreCase = true)
}

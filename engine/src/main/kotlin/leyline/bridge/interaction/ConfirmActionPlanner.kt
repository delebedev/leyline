package leyline.bridge.interaction

import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.player.PlayerActionConfirmMode
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import forge.util.Localizer
import leyline.bridge.handoff.AutomaticAnswerRule
import leyline.bridge.handoff.OptionalActionPrompt
import leyline.bridge.handoff.PromptRouteResolver
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.types.StaticChoiceIds
import leyline.game.mapping.PromptIds

/** Plans are consumed synchronously on the callback thread, not retained by the planner. */
sealed interface ConfirmActionPlan {
    /** Answer Yes without asking, under a named [rule]. */
    data class Automatic(
        val rule: AutomaticAnswerRule,
    ) : ConfirmActionPlan

    data class CommanderReturn(
        val hostCard: Card,
    ) : ConfirmActionPlan

    data class OptionalAction(
        val hostCard: Card?,
        val defaultOnTimeout: Boolean,
        val forceSnapshotBeforePrompt: Boolean,
        val logContext: String,
        val prompt: OptionalActionPrompt? = null,
    ) : ConfirmActionPlan

    /**
     * A search of the library and/or [alternatives] (`OriginAlternative$`), asked as one zone
     * choice instead of Forge's run of per-zone questions; [SearchZoneRun] answers the rest
     * of the run. The player must pick a zone unless the search is [optional].
     */
    data class SearchZones(
        val alternatives: List<ZoneType>,
        val optional: Boolean,
        val sourceEntityId: Int?,
    ) : ConfirmActionPlan {
        val zones: List<ZoneType> get() = listOf(ZoneType.Library) + alternatives
    }

    sealed interface Choice : ConfirmActionPlan {
        val options: List<String>
        val sourceEntityId: Int?
        val route: ResolvedPromptRoute

        /** Forge's own option labels, asked as a named choice; option 0 means Yes. */
        data class Labels(
            override val options: List<String>,
            override val sourceEntityId: Int?,
        ) : Choice {
            override val route = PromptRouteResolver.resolve(PromptSemantic.NamedChoice)
        }

        data class Parity(
            override val options: List<String>,
            override val sourceEntityId: Int?,
            val optionIds: List<Int>,
        ) : Choice {
            override val route = PromptRouteResolver.resolve(PromptSemantic.StaticParityChoice)
        }
    }
}

/**
 * Owns confirmAction precedence while the resolving callback and shown card are available.
 *
 * Every confirmation is asked unless it matches an [AutomaticAnswerRule]. Yes/No
 * confirmations ask through the optional-action gate; Forge's own labels ask as a
 * named choice. The first question of a search over the library and alternative zones
 * asks one zone choice ([ConfirmActionPlan.SearchZones]); its later questions never
 * reach the planner.
 */
object ConfirmActionPlanner {
    @Suppress("CyclomaticComplexMethod")
    fun plan(
        sa: SpellAbility?,
        mode: PlayerActionConfirmMode?,
        message: String?,
        options: List<String>?,
        cardToShow: Card?,
    ): ConfirmActionPlan {
        val hostCard = cardToShow ?: sa?.hostCard
        return when {
            SpellAbilityShapes.isParadigmCopyCast(sa) || SpellAbilityShapes.isParadigmCopyCard(cardToShow) ->
                ConfirmActionPlan.Automatic(AutomaticAnswerRule.ParadigmCopyCast)
            // With labels, the same mode asks an effect's choice between two destinations.
            mode == PlayerActionConfirmMode.ChangeZoneToAltDestination &&
                options.isNullOrEmpty() &&
                hostCard?.isRealCommander == true ->
                ConfirmActionPlan.CommanderReturn(hostCard)
            mode == PlayerActionConfirmMode.ChangeZoneFromAltSource &&
                sa?.hasParam("OriginAlternative") == true &&
                ForgeMessages.isSearchLibrary(message) ->
                ConfirmActionPlan.SearchZones(
                    ZoneType.listValueOf(sa.getParam("OriginAlternative")),
                    sa.hasParam("Optional"),
                    hostCard?.id?.takeIf { it > 0 },
                )
            mode == PlayerActionConfirmMode.ChangeZoneGeneral && ForgeMessages.isCancelSearch(message) ->
                ConfirmActionPlan.Automatic(AutomaticAnswerRule.SearchSelectionSubmitted)
            cardToShow != null && mode == null && ForgeMessages.precedesOptionalCast(message) ->
                ConfirmActionPlan.Automatic(AutomaticAnswerRule.PlayEffectPrecedesOptionalCast)
            sa?.api == ApiType.Endure ->
                ConfirmActionPlan.OptionalAction(
                    hostCard,
                    true,
                    false,
                    "confirmAction:Endure",
                    OptionalActionPrompt(PromptIds.ENDURE_PUT_COUNTERS),
                )
            sa?.api == ApiType.CopySpellAbility && sa.hasParam("Optional") ->
                ConfirmActionPlan.OptionalAction(hostCard, false, true, "confirmAction:Optional", effectPrompt(sa, message))
            sa?.api == ApiType.RearrangeTopOfLibrary && sa.hasParam("MayShuffle") ->
                ConfirmActionPlan.OptionalAction(
                    hostCard,
                    false,
                    true,
                    "confirmAction:MayShuffle",
                    OptionalPromptCatalog.shuffle(),
                )
            sa?.api == ApiType.Repeat && sa.hasParam("RepeatOptional") ->
                ConfirmActionPlan.OptionalAction(hostCard, false, true, "confirmAction:RepeatOptional", OptionalActionPrompts.forEffect(sa))
            // Forge supplies the preview separately. A blind reveal has none.
            sa != null && ForgeMessages.isRevealToOthers(message) ->
                askPlan(options, sa.hostCard, OptionalActionPrompts.forReveal(sa, cardToShow))
            // A resolving optional transfer must expose its current zones before consent.
            sa?.api == ApiType.ChangeZone &&
                sa.hasParam("Optional") &&
                (mode == null || mode == PlayerActionConfirmMode.ChangeZoneGeneral) ->
                ConfirmActionPlan.OptionalAction(hostCard, false, true, "confirmAction:OptionalZoneChange", effectPrompt(sa, message))
            else -> askPlan(options, hostCard, effectPrompt(sa, message, cardToShow))
        }
    }

    /** The effect's own question, identified by its callback shape or its localized template. */
    private fun effectPrompt(
        sa: SpellAbility?,
        message: String?,
        cardToShow: Card? = null,
    ): OptionalActionPrompt? {
        if (sa == null) return null
        OptionalActionPrompts.forExplore(sa, cardToShow)?.let { return it }
        return if (ForgeMessages.asksForEffect(sa.api, message)) OptionalActionPrompts.forEffect(sa) else null
    }

    private fun askPlan(
        options: List<String>?,
        hostCard: Card?,
        prompt: OptionalActionPrompt?,
    ): ConfirmActionPlan {
        val labels = options?.takeIf { it.isNotEmpty() }?.toList() ?: YES_NO
        val sourceEntityId = hostCard?.id?.takeIf { it > 0 }
        val parityIds = StaticChoiceIds.parityIdsForNames(labels)
        return when {
            parityIds != null -> ConfirmActionPlan.Choice.Parity(labels, sourceEntityId, parityIds)
            labels != YES_NO || hostCard == null -> ConfirmActionPlan.Choice.Labels(labels, sourceEntityId)
            // The gate publishes the pre-decision state and declines on timeout.
            else -> ConfirmActionPlan.OptionalAction(hostCard, false, true, "confirmAction", prompt)
        }
    }

    private val YES_NO = listOf("Yes", "No")
}

/** Recognizes Forge confirmation messages by their localized templates. */
internal object ForgeMessages {
    fun isCancelSearch(message: String?): Boolean = matches(message, "lblCancelSearchUpToSelectNumCards")

    /** The first question of a search with alternative zones: whether to search the library. */
    fun isSearchLibrary(message: String?): Boolean =
        message != null && message.startsWith(Localizer.getInstance().getMessage("lblSearchLibrary"))

    /** Play-effect and Discover confirmations that Forge follows with `playSaFromPlayEffect`. */
    fun precedesOptionalCast(message: String?): Boolean =
        matches(message, "lblDoYouWantPlayCard") ||
            matches(message, "lblDoYouWantPlayCardTransformed") ||
            matches(message, "lblDiscoverChoice")

    /**
     * The optional "as though it weren't blocked" question. The divide and assign-to-a-creature keyword
     * questions share its confirm mode and differ only by message. The template takes no argument.
     */
    fun isAssignAsUnblocked(message: String?): Boolean =
        message != null && message == Localizer.getInstance().getMessage("lblAssignCombatDamageWerentBlocked")

    /** Butcher Orgg's keyword question: divide its combat damage as the player chooses. */
    fun isDivideAsChosen(
        message: String?,
        card: Card,
    ): Boolean = message != null && message == Localizer.getInstance().getMessage("lblAssignCombatDamageAsChoose", card.translatedName)

    /** Cunning Giant's keyword question: an unblocked attacker assigns its combat damage to a creature. */
    fun isAssignToCreature(
        message: String?,
        card: Card,
    ): Boolean = message != null && message == Localizer.getInstance().getMessage("lblAssignCombatDamageToCreature", card.translatedName)

    /**
     * Dividing combat damage as you choose (Butcher Orgg) or an unblocked attacker assigning it to a creature
     * (Cunning Giant): optional combat damage questions an automated answer declines.
     */
    fun hasAlternativeCombatDamage(card: Card): Boolean = ALTERNATIVE_COMBAT_DAMAGE.any(card::hasKeyword)

    private val ALTERNATIVE_COMBAT_DAMAGE =
        listOf(
            "You may assign CARDNAME's combat damage divided as you choose among " +
                "defending player and/or any number of creatures they control.",
            "If CARDNAME is unblocked, you may have it assign its combat damage to a creature defending player controls.",
        )

    /** The optional reveal of a card the player looked at. */
    fun isRevealToOthers(message: String?): Boolean =
        message != null && message == Localizer.getInstance().getMessage("lblRevealCardToOtherPlayers")

    /** True when [message] is the question Forge asks before the [api] effect itself happens. */
    fun asksForEffect(
        api: ApiType?,
        message: String?,
    ): Boolean =
        when {
            api == ApiType.Mill -> startsLike(message, "lblDoYouWantToMill")
            api == ApiType.Draw -> matches(message, "lblDoYouWantDrawCards")
            api == ApiType.DigUntil -> message != null && message == Localizer.getInstance().getMessage("lblDoYouWantDigYourLibrary")
            api == ApiType.Sacrifice -> matches(message, "lblDoYouWantSacrificeThis")
            api == ApiType.CopySpellAbility -> matches(message, "lblDoyouWantCopyTheSpell")
            api == ApiType.ChangeZone ->
                startsLike(message, "lblSearchPlayerZoneConfirm") ||
                    startsLike(message, "lblDoYouWantMoveTargetFromOriToDest") ||
                    startsLike(message, "lblPutThatCardFromPlayerOriginToDestination")
            else -> false
        }

    /** True when [message] starts as the template [key] does, before its first argument. */
    private fun startsLike(
        message: String?,
        key: String,
    ): Boolean {
        val prefix = Localizer.getInstance().getMessage(key, PLACEHOLDER, PLACEHOLDER, PLACEHOLDER).substringBefore(PLACEHOLDER)
        return message != null && prefix.isNotEmpty() && message.startsWith(prefix)
    }

    /** True when [message] is the template [key] with its one argument filled in. */
    private fun matches(
        message: String?,
        key: String,
    ): Boolean {
        if (message == null) return false
        val template = Localizer.getInstance().getMessage(key, PLACEHOLDER)
        val prefix = template.substringBefore(PLACEHOLDER)
        val suffix = template.substringAfter(PLACEHOLDER, "")
        if (prefix == template) return false
        return message.length > prefix.length + suffix.length && message.startsWith(prefix) && message.endsWith(suffix)
    }

    private const val PLACEHOLDER = "\u0000"
}

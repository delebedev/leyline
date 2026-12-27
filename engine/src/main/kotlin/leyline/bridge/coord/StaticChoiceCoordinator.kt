package leyline.bridge.coord

import forge.card.CardType
import forge.card.ColorSet
import forge.card.ICardFace
import forge.card.MagicColor
import forge.game.card.Card
import forge.game.card.CardCollectionView
import forge.game.player.PlayerController.BinaryChoiceType
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import leyline.bridge.handoff.AutomaticAnswerRule
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.handoff.PromptOptionGap
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.PromptRouteResolver
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.handoff.askingAbility
import leyline.bridge.handoff.recordGapAnswer
import leyline.bridge.handoff.recordOptionGap
import leyline.bridge.interaction.ConfirmActionPlan
import leyline.bridge.reflectsSacrificedMana
import leyline.bridge.types.SeatId
import leyline.bridge.types.StaticChoiceIds
import leyline.game.mapping.ZoneIds
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.StaticList

/** Routes Forge static enum choices through static-list SelectN prompts. */
class StaticChoiceCoordinator(
    private val bridge: InteractivePromptBridge,
) {
    fun chooseNumber(
        sa: SpellAbility,
        title: String,
        values: List<Int>,
    ): Int {
        require(values.isNotEmpty()) { "Number choice requires an offered value" }
        if (values.size == 1) return values.single()
        val selected =
            bridge.requestStaticChoice(
                PromptRequest(
                    promptType = "choose_one",
                    message = title,
                    options = values.map(Int::toString),
                    route = PromptRouteResolver.resolve(PromptSemantic.NamedChoice),
                    sourceEntityId = sourceEntityId(sa),
                    staticOptionIds = values.indices.map { it + 1 },
                ),
            )
        return values[selected.single()]
    }

    /**
     * Asks which of two separated piles to take. Forge's GUI form re-asks until a
     * pile caption is picked, so the choice is offered over the two piles directly.
     * [faceDown] is Forge's FaceDown value: "False" shows both piles, "One" hides
     * pile 1, "True" hides both. Returns true when pile 1 is chosen.
     */
    fun chooseCardsPile(
        sa: SpellAbility,
        pile1: CardCollectionView,
        pile2: CardCollectionView,
        faceDown: String,
    ): Boolean {
        val selected =
            bridge.requestStaticChoice(
                PromptRequest(
                    promptType = "choose_one",
                    message = "Choose a pile",
                    options =
                        listOf(
                            pileLabel(1, pile1, shown = faceDown == "False"),
                            pileLabel(2, pile2, shown = faceDown != "True"),
                        ),
                    route = PromptRouteResolver.resolve(PromptSemantic.NamedChoice),
                    sourceEntityId = sourceEntityId(sa),
                    staticOptionIds = listOf(1, 2),
                ),
            )
        return selected.firstOrNull() != 1
    }

    private fun pileLabel(
        number: Int,
        pile: CardCollectionView,
        shown: Boolean,
    ): String =
        when {
            pile.isEmpty() -> "Pile $number: no cards"
            shown -> "Pile $number: ${pile.joinToString { it.name }}"
            else -> "Pile $number: ${pile.size} face-down card${if (pile.size == 1) "" else "s"}"
        }

    fun chooseDungeon(
        faces: List<ICardFace>,
        sa: SpellAbility,
    ): ICardFace {
        val ids = faces.map { bridge.resolveCardNameGrpId(it.name) }
        return faces[catalogChoice(faces.map { it.name }, ids, sa, PromptSemantic.DungeonChoice)]
    }

    fun chooseRoom(
        spells: List<SpellAbility>,
        sa: SpellAbility,
    ): SpellAbility {
        val ids = spells.map { bridge.resolveAbilityIdentity(it)?.abilityGrpId }
        return spells[catalogChoice(spells.map { it.getParam("RoomName") }, ids, sa, PromptSemantic.DungeonRoomChoice)]
    }

    /** Asks over the options' catalog rows [ids], or by name when the catalog lacks a row for any of them. */
    private fun catalogChoice(
        labels: List<String>,
        ids: List<Int?>,
        sa: SpellAbility,
        semantic: PromptSemantic,
    ): Int {
        val unlabelled = ids.indices.filter { ids[it] == null }
        val request =
            PromptRequest(
                promptType = "choose_one",
                message = "Choose dungeon or room",
                options = labels,
                route = PromptRouteResolver.resolve(if (unlabelled.isEmpty()) semantic else PromptSemantic.NamedChoice),
                staticOptionIds = if (unlabelled.isEmpty()) ids else ids.indices.map { it + 1 },
                sourceEntityId = sa.hostCard.id,
                askingAbility = bridge.askingAbility(sa),
            )
        if (unlabelled.isNotEmpty()) bridge.recordOptionGap(request, PromptOptionGap.MissingLabel, unlabelled)
        return checkNotNull(bridge.requestStaticChoice(request).singleOrNull()) { "Dungeon choice requires one answer" }
    }

    fun confirmAction(
        plan: ConfirmActionPlan.Choice,
        message: String,
    ): Boolean {
        val parityIds = (plan as? ConfirmActionPlan.Choice.Parity)?.optionIds
        val result =
            requestChoice(
                PromptRequest(
                    promptType = "confirm",
                    message = message,
                    options = plan.options,
                    min = 1,
                    max = 1,
                    defaultIndex = 0,
                    route = plan.route,
                    sourceEntityId = plan.sourceEntityId,
                    staticList = if (parityIds != null) StaticList.Parities else null,
                    staticOptionIds = parityIds ?: plan.options.indices.map { it + 1 },
                ),
            )
        return result.firstOrNull() == 0
    }

    /** Asks which of [plan]'s zones, belonging to [searcher], to search. */
    fun chooseSearchZones(
        plan: ConfirmActionPlan.SearchZones,
        searcher: SeatId,
    ): Set<ZoneType> {
        val zones = plan.zones
        val selected =
            requestChoice(
                PromptRequest(
                    promptType = "choose_zones",
                    message = "Select zones to search",
                    options = zones.map { it.translatedName },
                    min = if (plan.optional) 0 else 1,
                    max = zones.size,
                    defaultIndex = 0,
                    route = PromptRouteResolver.resolve(PromptSemantic.SearchZoneChoice),
                    sourceEntityId = plan.sourceEntityId,
                    staticOptionIds = zones.map { zoneId(it, searcher) },
                ),
            )
        return selected.mapNotNull(zones::getOrNull).toSet()
    }

    /**
     * Asks the player to order [abilities], their simultaneous triggered abilities in Forge's
     * resolve order, one pick at a time: each pick goes onto the stack next, beneath every
     * ability still to be ordered, and the last one goes on top unasked. An automatic-order
     * answer, or no answer, leaves the rest in Forge's order above the abilities already placed.
     * Returns the abilities in resolve order.
     */
    fun orderTriggers(abilities: List<SpellAbility>): List<SpellAbility> {
        if (!bridge.publishesPrompts()) return abilities
        val placed = mutableListOf<SpellAbility>()
        val remaining = abilities.toMutableList()
        bridge.orderingTriggers = abilities
        while (remaining.size > 1) {
            val picks =
                bridge
                    .requestStaticChoice(
                        PromptRequest(
                            promptType = "order_triggers",
                            message = "Order simultaneous triggered abilities",
                            options = remaining.map { it.toString() },
                            min = 1,
                            max = remaining.size,
                            defaultIndex = 0,
                            route = PromptRouteResolver.resolve(PromptSemantic.TriggerOrderChoice),
                            staticOptionIds = remaining.map { it.id },
                        ),
                    ).map(remaining::get)
            if (picks.isEmpty()) break
            placed += picks
            remaining.removeAll(picks.toSet())
        }
        // Forge puts its list onto the stack last entry first. Until [triggersPlaced], the abilities
        // it has not placed yet stay in Pending.
        return remaining + placed.reversed()
    }

    /** Forge has put this seat's ordered triggers on the stack, or dropped those it could not place. */
    fun triggersPlaced() {
        bridge.orderingTriggers = emptyList()
    }

    @Suppress("ElseCaseInsteadOfExhaustiveWhen") // Only these zones are searched alongside the library.
    private fun zoneId(
        zone: ZoneType,
        seat: SeatId,
    ): Int =
        when (zone) {
            ZoneType.Library -> ZoneIds.libraryOf(seat)
            ZoneType.Graveyard -> ZoneIds.graveyardOf(seat)
            ZoneType.Hand -> ZoneIds.handOf(seat)
            ZoneType.Sideboard -> ZoneIds.sideboardOf(seat)
            else -> error("No searchable zone ID for $zone")
        }

    /**
     * Asks whether [bidder] tops the high [bid] in a life-bidding round. Forge asks every
     * bidder each round, including the current high bidder; that bidder lets its bid stand.
     */
    fun confirmBid(
        sa: SpellAbility,
        message: String,
        bid: Int,
        holdsBid: Boolean,
    ): Boolean {
        val request =
            PromptRequest(
                promptType = "confirm",
                message = message,
                options = listOf("Top the high bid of $bid life", LET_BID_STAND),
                defaultIndex = 1,
                route = PromptRouteResolver.resolve(PromptSemantic.NamedChoice),
                sourceEntityId = sourceEntityId(sa),
                staticOptionIds = listOf(1, 2),
            )
        if (holdsBid) {
            bridge.recordAutomaticAnswer(request, AutomaticAnswerRule.HighBidderHoldsBid, listOf(1))
            return false
        }
        return requestChoice(request).firstOrNull() == 0
    }

    fun chooseBinary(
        sa: SpellAbility?,
        question: String?,
        kindOfChoice: BinaryChoiceType?,
        defaultVal: Boolean?,
    ): Boolean {
        val labels = binaryLabels(kindOfChoice)
        val parityIds = StaticChoiceIds.parityIdsForNames(labels)
        val result =
            requestChoice(
                PromptRequest(
                    promptType = "confirm",
                    message = question ?: "Choose one",
                    options = labels,
                    min = 1,
                    max = 1,
                    defaultIndex = if (defaultVal != false) 0 else 1,
                    route =
                        when {
                            parityIds != null -> PromptRouteResolver.resolve(PromptSemantic.StaticParityChoice)
                            kindOfChoice == BinaryChoiceType.HeadsOrTails ->
                                ResolvedPromptRoute.AutoResolve(PromptSemantic.Generic, AutomaticAnswerRule.CoinFlipCall)
                            else -> PromptRouteResolver.resolve(PromptSemantic.Generic)
                        },
                    sourceEntityId = sourceEntityId(sa),
                    staticList = if (parityIds != null) StaticList.Parities else null,
                    staticOptionIds = parityIds.orEmpty(),
                ),
            )
        return result.firstOrNull() == 0
    }

    /**
     * Asks for one of Forge's offered [colors]. All five are the complete color list;
     * fewer, such as every color but one already chosen, are a restricted card-color
     * list, so the player cannot pick a color Forge would not take.
     */
    fun chooseColor(
        message: String,
        sa: SpellAbility?,
        colors: ColorSet,
        askForManaAbility: Boolean = false,
    ): Byte {
        val cntColors = colors.countColors()
        if (cntColors == 0) return 0
        if (cntColors == 1) return colors.color
        // A cost-dependent choice was not available in the offer, so it still needs an answer.
        if (sa?.isManaAbility() == true && !askForManaAbility && !sa.reflectsSacrificedMana()) {
            return colors.orderedColors.first().colorMask
        }

        val colorChoices = colors.orderedColors.toList()
        val colorOptions = colorChoices.map { it.translatedName }
        log.debug("chooseColor: options={}", colorOptions)
        val indices =
            requestChoice(
                PromptRequest(
                    promptType = "choose_one",
                    message = message,
                    options = colorOptions,
                    min = 1,
                    max = 1,
                    defaultIndex = 0,
                    route = PromptRouteResolver.resolve(PromptSemantic.StaticColorChoice),
                    sourceEntityId = sourceEntityId(sa),
                    staticList = StaticChoiceIds.colorListFor(colors),
                    staticOptionIds = colorChoices.mapNotNull { StaticChoiceIds.colorIdForMask(it.colorMask) },
                ),
            )
        val idx = indices.firstOrNull() ?: return 0
        if (idx >= colorOptions.size) return 0
        return colorChoices[idx].colorMask
    }

    /** Returns the selected protection quality, preserving Forge's offered strings and order. */
    fun chooseProtectionType(
        sa: SpellAbility,
        choices: List<String>,
    ): String? {
        if (choices.isEmpty()) return null
        val ids =
            choices.map { choice ->
                if (choice.equals("colorless", ignoreCase = true)) {
                    0
                } else {
                    StaticChoiceIds.colorIdForName(choice)
                }
            }
        val colorOnly = ids.all { it != null }
        val selected =
            requestChoice(
                PromptRequest(
                    promptType = "choose_one",
                    message = "Choose protection",
                    options = choices,
                    min = 1,
                    max = 1,
                    defaultIndex = 0,
                    route = PromptRouteResolver.resolve(if (colorOnly) PromptSemantic.StaticColorChoice else PromptSemantic.NamedChoice),
                    sourceEntityId = sourceEntityId(sa),
                    staticList = StaticList.CardColors.takeIf { colorOnly },
                    staticOptionIds = if (colorOnly) ids.filterNotNull() else choices.indices.map { it + 1 },
                ),
            ).firstOrNull()
        return choices.getOrNull(selected ?: 0)
    }

    fun chooseColorAllowColorless(
        message: String,
        card: Card,
        colors: ColorSet,
    ): Byte {
        if (colors.isColorless) return MagicColor.COLORLESS
        val colorChoices = colors.orderedColors.toList() + MagicColor.Color.COLORLESS
        val indices =
            requestChoice(
                PromptRequest(
                    promptType = "choose_one",
                    message = message,
                    options = colorChoices.map { it.translatedName },
                    min = 1,
                    max = 1,
                    defaultIndex = 0,
                    route = PromptRouteResolver.resolve(PromptSemantic.StaticColorChoice),
                    sourceEntityId = card.id,
                    staticList = StaticList.CardColors,
                    staticOptionIds =
                        colorChoices.map {
                            if (it == MagicColor.Color.COLORLESS) 0 else checkNotNull(StaticChoiceIds.colorIdForMask(it.colorMask))
                        },
                ),
            )
        return colorChoices.getOrNull(indices.firstOrNull() ?: -1)?.colorMask ?: MagicColor.COLORLESS
    }

    fun chooseColors(
        message: String,
        sa: SpellAbility?,
        min: Int,
        max: Int,
        options: ColorSet,
    ): ColorSet {
        if (options.countColors() == 0) return ColorSet.fromMask(0)
        // "Up to N" colors filtered to fewer than N offered asks for at most the offered ones.
        val boundedMax = max.coerceAtMost(options.countColors())
        val boundedMin = min.coerceAtMost(boundedMax)
        if (options.countColors() == boundedMin && boundedMin == boundedMax) return options

        val colorChoices = options.orderedColors.toList()
        val indices =
            requestChoice(
                PromptRequest(
                    promptType = "choose_colors",
                    message = message,
                    options = colorChoices.map { it.translatedName },
                    min = boundedMin,
                    max = boundedMax,
                    defaultIndex = 0,
                    route = PromptRouteResolver.resolve(PromptSemantic.StaticColorChoice),
                    sourceEntityId = sourceEntityId(sa),
                    staticList = StaticChoiceIds.colorListFor(options),
                    staticOptionIds = colorChoices.mapNotNull { StaticChoiceIds.colorIdForMask(it.colorMask) },
                ),
            )
        val mask = indices.fold(0) { acc, idx -> acc or (colorChoices.getOrNull(idx)?.colorMask?.toInt() ?: 0) }
        return ColorSet.fromMask(mask)
    }

    /** Each mana unit gets a correlated static-color choice; counts retain repeated colors. */
    fun specifyManaCombo(
        sa: SpellAbility,
        colors: ColorSet,
        amount: Int,
        different: Boolean,
    ): Map<Byte, Int> {
        val allocation = linkedMapOf<Byte, Int>()
        var available = colors
        repeat(amount) { index ->
            val selected = chooseColors("Choose mana (${index + 1} of $amount)", sa, 1, 1, available).color
            allocation[selected] = (allocation[selected] ?: 0) + 1
            if (different) available = ColorSet.fromMask(available.color.toInt() and selected.toInt().inv())
        }
        return allocation
    }

    /**
     * Offers every type in Forge's [validTypes] but [NOT_A_CARD_TYPE], each with its enum value when it has one.
     * Projection decides which types the request can show; the choice is answered without
     * a prompt when it shows fewer than two, unless the choice is optional and shows one
     * type, and falls back to the first type it shows.
     */
    fun chooseSomeType(
        kindOfType: String,
        sa: SpellAbility?,
        validTypes: Collection<String>,
        isOptional: Boolean,
    ): String? {
        val isCardType = kindOfType == "Card"
        val types = if (isCardType) validTypes.filterNot { it == NOT_A_CARD_TYPE } else validTypes.sorted()
        val choices =
            types.map { type -> type to if (isCardType) StaticChoiceIds.cardTypeIdFor(type) else StaticChoiceIds.subtypeIdFor(type) }

        fun request(defaultIndex: Int = 0) =
            PromptRequest(
                promptType = "choose_type",
                message = "Choose a ${kindOfType.lowercase()} type",
                options = choices.map { it.first },
                min = if (isOptional) 0 else 1,
                max = 1,
                defaultIndex = defaultIndex,
                route =
                    PromptRouteResolver.resolve(
                        if (isCardType) PromptSemantic.StaticCardTypeChoice else PromptSemantic.StaticSubtypeChoice,
                    ),
                sourceEntityId = sourceEntityId(sa),
                staticList = if (isCardType) StaticList.CardTypes else StaticList.SubTypes,
                staticOptionIds = choices.map { it.second },
            )

        // Without a published window, only types with an enum value count as shown.
        val shown =
            bridge.publishingStaticChoiceRuntime()?.takeIf { choices.isNotEmpty() }?.shownOptions(request())
                ?: choices.indices.filter { choices[it].second != null }
        val unmapped = choices.indices - shown.toSet()
        if (shown.size < 2 && !(isOptional && shown.size == 1)) {
            val answer = if (isOptional) null else shown.firstOrNull()?.let { choices[it].first } ?: validTypes.firstOrNull { it in types }
            val answered = listOfNotNull(answer?.let { choices.indexOfFirst { pair -> pair.first == it } })
            when {
                unmapped.isNotEmpty() -> bridge.recordGapAnswer(request(), PromptOptionGap.UnmappedValue, unmapped, answered)
                choices.isEmpty() -> bridge.recordAutomaticAnswer(request(), AutomaticAnswerRule.NoSelectableOption, answered)
                else -> bridge.recordAutomaticAnswer(request(), AutomaticAnswerRule.SingleLegalOption, answered)
            }
            return answer
        }
        if (unmapped.isNotEmpty()) bridge.recordOptionGap(request(), PromptOptionGap.UnmappedValue, unmapped)

        val idx = requestChoice(request(defaultIndex = shown.first())).firstOrNull()
        return idx?.let { choices.getOrNull(it)?.first } ?: if (isOptional) null else choices[shown.first()].first
    }

    @Suppress("ElseCaseInsteadOfExhaustiveWhen")
    private fun binaryLabels(kindOfChoice: BinaryChoiceType?): List<String> =
        when (kindOfChoice) {
            BinaryChoiceType.HeadsOrTails -> listOf("Heads", "Tails")
            BinaryChoiceType.TapOrUntap -> listOf("Tap", "Untap")
            BinaryChoiceType.OddsOrEvens -> listOf("Odds", "Evens")
            BinaryChoiceType.UntapOrLeaveTapped -> listOf("Untap", "Leave Tapped")
            BinaryChoiceType.PlayOrDraw -> listOf("Play", "Draw")
            BinaryChoiceType.LeftOrRight -> listOf("Left", "Right")
            BinaryChoiceType.AddOrRemove -> listOf("Add Counter", "Remove Counter")
            BinaryChoiceType.IncreaseOrDecrease -> listOf("Increase", "Decrease")
            else -> listOf("Yes", "No")
        }

    private fun sourceEntityId(sa: SpellAbility?): Int? = sa?.hostCard?.id?.takeIf { it > 0 }

    private fun requestChoice(request: PromptRequest): List<Int> =
        if (request.route is ResolvedPromptRoute.StaticChoice) {
            bridge.requestStaticChoice(request)
        } else {
            bridge.requestChoice(request)
        }

    companion object {
        private val log = LoggerFactory.getLogger(StaticChoiceCoordinator::class.java)
        const val LET_BID_STAND = "Let the high bid stand"

        /**
         * Forge's core type for sticker sheets. Sticker sheets are not cards and have no
         * characteristics (CR 123.2), and it is not among the card types of CR 205.2a, so
         * no object can have it: a card type choice leaves it out and loses no player choice.
         */
        private val NOT_A_CARD_TYPE = CardType.CoreType.Stickers.name
    }
}

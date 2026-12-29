package leyline.game.mapping

import leyline.bridge.handoff.GraveyardExileFilter

/** Protocol prompt IDs matching expected protocol values. */
object PromptIds {
    /** Cast a revealed card without paying its mana cost: the free-cast offer's prompt unless [freeCastOffer] names another. */
    const val FREE_CAST_FROM_REVEAL = 1134

    /**
     * Free-cast offers worded for one granting ability: Dreadhorde Arcanist's attack trigger, Daring
     * Waverider's enters trigger and Mad Wizard's Lair. Keyed by ability, because each wording names
     * that card's own restriction (its power, mana value 4, "one of them"), which no script parameter
     * separates from play effects worded otherwise.
     */
    private val FREE_CAST_BY_ABILITY = mapOf(133064 to 7445, 173876 to 13194, 146081 to 8369)

    /** The prompt of the offer to cast a card without paying its mana cost, granted by [abilityGrpId]. */
    fun freeCastOffer(abilityGrpId: Int): Int = FREE_CAST_BY_ABILITY[abilityGrpId] ?: FREE_CAST_FROM_REVEAL

    const val PASS_PRIORITY = 2
    const val DECLARE_ATTACKERS = 6
    const val ORDER_BLOCKERS = 7
    const val INSUFFICIENT_BLOCKERS = 117
    const val CANNOT_BLOCK_ALONE = 119
    const val MUST_BE_BLOCKED = 121
    const val MUST_ATTACK = 124
    const val MUST_BLOCK = 125
    const val ASSIGN_DAMAGE = 8

    /** Assign damage for an attacker that can assign it as though it weren't blocked. */
    const val ASSIGN_DAMAGE_IGNORE_BLOCKERS = 127
    const val SELECT_TARGETS = 10
    const val TARGET_CREATURE_YOU_CONTROL = 152
    const val TARGET_NONLAND_PERMANENT = 1061
    const val TARGET_CREATURE = 1010
    const val TARGET_OPPONENT_CREATURE = 1014
    const val TARGET_OPPONENT = 1038
    const val EXILE_FROM_OPPONENT_HAND = 7142
    const val TARGET_CREATURE_YOU_DONT_CONTROL = 1112
    const val TARGET_CREATURE_OR_PLANESWALKER_YOU_DONT_CONTROL = 2401
    const val CHOOSE_ANY_TARGET = 11869
    const val PAY_COSTS = 11
    const val CASTING_TIME_OPTIONS = 23

    /** Static SelectN choice — type and parity prompts use this loc key. */
    const val CHOOSE_TYPE = 23

    /** Order simultaneous triggered abilities, one pick at a time. */
    const val ORDER_TRIGGERED_ABILITIES = 23
    const val MATCH_RESULT_WIN_LOSS = 27

    /** Post-game "reveal hand" option. */
    const val REVEAL_HAND = 29

    /** Post-game "draw card" option. */
    const val DRAW_CARD = 30
    const val MULLIGAN = 34
    const val STARTING_PLAYER = 37

    /** Informational PromptReq after a coin flip resolves. */
    const val COIN_FLIP = 46

    /** Legend rule "choose which to keep". */
    const val SELECT_N_LEGEND_RULE = 72

    const val GROUP_SCRY = 92
    const val GROUP_SURVEIL = 129

    /** "Separate the top five cards of your library into two piles." Used for pile splits without a more specific prompt. */
    const val GROUP_PILES = 11320

    /** "Separate all permanents a player controls into two piles." */
    const val GROUP_PILES_PERMANENTS = 11283

    /** "Separate cards into a face-down pile and a face-up pile." */
    const val GROUP_PILES_FACE_DOWN = 13392

    /** "Search for a basic land card." */
    const val SEARCH_BASIC_LAND = 1065

    /** "Search for a card." */
    const val SEARCH_CARD = 1030

    /** "Search for a creature card." */
    const val SEARCH_CREATURE = 1305

    /** "Search for an Island card." */
    const val SEARCH_ISLAND = 11626

    /** "Search for a Swamp card." */
    const val SEARCH_SWAMP = 3926

    /** "Search for a Mountain card." */
    const val SEARCH_MOUNTAIN = 5595

    /** "Search for a basic Plains card." */
    const val SEARCH_BASIC_PLAINS = 5388

    const val SEARCH_FROM_GROUPS = 3713
    const val SELECT_REPLACEMENT = 74

    /** Static SelectN color choice — "Choose a color." */
    const val CHOOSE_COLOR = 118

    /** Mandatory additional cost (discard). Client expects PayCostsReq promptId=1024. */
    const val DISCARD_COST = 1024
    const val DISCARD_TO_HAND_SIZE = 14

    /** "Perform opening hand actions." The opening-hand actions request (ActionsAvailableReq) before the first turn. */
    const val OPENING_HAND_ACTIONS = 114

    /**
     * "Pay {X}?": an optional mana payment (OptionalActionMessage), such as an optional {X} or an
     * unless cost. An optional action with no prompt of its own sends no prompt at all, never this one.
     */
    const val OPTIONAL_PAY_MANA = 1159

    // Optional actions' own questions (OptionalActionMessage), chosen by
    // leyline.bridge.interaction.OptionalActionPrompts. `{2, Number}` and `{2, CardId}` read the
    // prompt's second parameter.

    /** "Search your library for a basic land card?" */
    const val OPTIONAL_SEARCH_BASIC_LAND = 1250

    /** "Search your library for basic land cards?" */
    const val OPTIONAL_SEARCH_BASIC_LANDS = 1235

    /** "Search your library for a creature card?" */
    const val OPTIONAL_SEARCH_CREATURE = 2545

    /** "Search your library for a card?" */
    const val OPTIONAL_SEARCH_CARD = 11038

    /** "Mill a card?" */
    const val OPTIONAL_MILL_1 = 8891

    /** "Mill two cards?" */
    const val OPTIONAL_MILL_2 = 6030

    /** "Mill three cards?" */
    const val OPTIONAL_MILL_3 = 6031

    /** "Mill four cards?" */
    const val OPTIONAL_MILL_4 = 9114

    /** "Mill {2, Number} cards?" */
    const val OPTIONAL_MILL_N = 14697

    /** "Draw a card?" */
    const val OPTIONAL_DRAW_1 = 1001

    /** "Draw two cards?" */
    const val OPTIONAL_DRAW_2 = 2447

    /** "Draw {2, Number} cards?" */
    const val OPTIONAL_DRAW_N = 6356

    /** "Pay 1 life?" */
    const val OPTIONAL_PAY_1_LIFE = 3003

    /** "Pay 2 life?" */
    const val OPTIONAL_PAY_2_LIFE = 2233

    /** "Pay 3 life?" */
    const val OPTIONAL_PAY_3_LIFE = 2248

    /** "Pay {2, Number} life?" */
    const val OPTIONAL_PAY_N_LIFE = 8167

    /** "Gain 1 life?" */
    const val OPTIONAL_GAIN_1_LIFE = 1056

    /** "Gain 2 life?" */
    const val OPTIONAL_GAIN_2_LIFE = 1191

    /** "Gain 3 life?" */
    const val OPTIONAL_GAIN_3_LIFE = 1955

    /** "Gain {2, Number} life?" */
    const val OPTIONAL_GAIN_N_LIFE = 13172

    /** "Pay {E}?" */
    const val OPTIONAL_PAY_1_ENERGY = 1151

    /** "Pay {E}{E}?" */
    const val OPTIONAL_PAY_2_ENERGY = 1150

    /** "Put a +1/+1 counter on {1, CardId}?" */
    const val OPTIONAL_PLUS_ONE_COUNTER_ON_IT = 1402

    /** "Put {2, Number} +1/+1 counters on {1, CardId}?" */
    const val OPTIONAL_PLUS_ONE_COUNTERS_ON_IT = 6378

    /** "Sacrifice {2, CardId}?" */
    const val OPTIONAL_SACRIFICE_IT = 12211

    /** "Exile it?" */
    const val OPTIONAL_EXILE_IT = 2217

    /** "Put it into your graveyard?" */
    const val OPTIONAL_PUT_IT_INTO_GRAVEYARD = 1759

    /** "Return {1, CardId} to its owner's hand?" */
    const val OPTIONAL_RETURN_ITSELF_TO_HAND = 3641

    /** "Return it to its owner's hand?" */
    const val OPTIONAL_RETURN_IT_TO_HAND = 7018

    /** "Transform {2, CardId}?" */
    const val OPTIONAL_TRANSFORM_IT = 12344

    /** "Repeat this process?" */
    const val OPTIONAL_REPEAT_PROCESS = 9773

    /** "Return Retriever Phoenix to the battlefield instead of learning?" */
    const val OPTIONAL_RETURN_INSTEAD_OF_LEARNING = 8328

    /** "Discard your hand?" */
    const val OPTIONAL_DISCARD_HAND = 8606

    /** "Copy that spell?" */
    const val OPTIONAL_COPY_SPELL = 1215

    /** "Copy that ability?" */
    const val OPTIONAL_COPY_ABILITY = 15175

    /** "Copy it?" */
    const val OPTIONAL_COPY_IT = 9117

    /** "Exile the top card of your library?" */
    const val OPTIONAL_EXILE_TOP_CARD = 13207

    /** "Reveal cards from the top of your library?" */
    const val OPTIONAL_REVEAL_FROM_TOP = 13399

    /** "Reveal that card?" */
    const val OPTIONAL_REVEAL_THAT_CARD = 3893

    /** "Return target creature card from your graveyard to your hand?" */
    const val OPTIONAL_RETURN_CREATURE_TO_HAND = 1063

    /** "Return target card from your graveyard to your hand?" */
    const val OPTIONAL_RETURN_CARD_TO_HAND = 1355

    /** "Return target artifact card from your graveyard to your hand?" */
    const val OPTIONAL_RETURN_ARTIFACT_TO_HAND = 1860

    /** "Tap {2, CardId}?" */
    const val OPTIONAL_TAP_IT = 13947

    /** "Untap {2, CardId}?" */
    const val OPTIONAL_UNTAP_IT = 11874

    /** Optional shuffle after ordering library cards. */
    const val OPTIONAL_SHUFFLE = 7221

    /** Commander zone replacement decision: "Move your commander to the command zone?" */
    const val COMMANDER_RETURN_TO_COMMAND = 144

    /** Learn mixed prompt: choose a Lesson from sideboard or discard a hand card. */
    const val LEARN_LESSON_OR_DISCARD = 147

    /** Learn Lesson-only prompt: choose a Lesson card owned outside the game. */
    const val LEARN_LESSON_ONLY = 148

    /** Learn discard-only prompt: discard a hand card when no Lesson is outside the game. */
    const val LEARN_DISCARD_ONLY = 149

    val LEARN = setOf(LEARN_LESSON_OR_DISCARD, LEARN_LESSON_ONLY, LEARN_DISCARD_ONLY)

    /** Endure trigger resolution "put +1/+1 counters or create a Spirit token" (OptionalActionMessage).
     *  Loc text: "Put N +1/+1 counters on this creature?" — Yes = counters, No = Spirit token. */
    const val ENDURE_PUT_COUNTERS = 13976

    /** Neutral single-card selection instruction. */
    const val CHOOSE_CARD = 2428

    /** "Put a card onto the battlefield. The other will go into your hand." */
    const val LIBRARY_SPLIT_TO_HAND = 1965

    const val SELECT_N = 1243

    /** "Select zones to search." — the zone choice of a search over several of the searcher's zones. */
    const val SELECT_ZONES_TO_SEARCH = 111

    /** Mutate target group — "Target a non-Human creature you own." */
    const val MUTATE_TARGET = 141

    /** Mentor target group — "target attacking creature with lesser power." */
    const val MENTOR_TARGET = 2247

    /**
     * Stock Up's outer-prompt loc key — "Put two of them into your hand."
     *
     * This value is Stock-Up-specific; other Dig-shape effects (Sleight of Hand,
     * Impulse, etc.) almost certainly need different loc keys. A card-specific
     * dispatcher keyed on `(sa.api == Dig, sa.hostCard.grpId, ChangeNum)` is
     * the right long-term home — today this constant is the only value we
     * have a confirmed-rendering integration for.
     */
    const val SELECT_N_STOCK_UP = 2490

    /** Manifest Dread: choose one of the top two cards to manifest. */
    const val MANIFEST_DREAD = 13125

    /** Inner prompt parameter used by Manifest Dread's resolution picker. */
    const val MANIFEST_DREAD_INNER_PARAMETER = 1

    /** Brainstorm-style putback prompt: choose cards to put into your library before ordering. */
    const val SELECT_N_LIBRARY_PUTBACK = 2035

    /** Inner SelectNReq.prompt PromptId Parameter value for look-and-pick prompts.
     *  The literal `2` is opaque (no dictionary entry) but is the value the
     *  client expects on this slot for resolution-time pick prompts. */
    const val SELECT_N_INNER_PARAMETER = 2

    /** Mandatory resolution-time sacrifice selection. */
    const val SELECT_N_SACRIFICE = 180
    const val SELECT_N_SACRIFICE_INNER_PARAMETER = 5

    /** Inner SelectNReq.prompt PromptId Parameter value for Learn prompts. */
    const val SELECT_N_LEARN_INNER_PARAMETER = 1

    const val CHOOSE_OR_COST = 1103
    const val CHOOSE_OR_COST_PAY_SACRIFICE = 1029
    const val CHOOSE_OR_COST_PAY_SACRIFICE_ARTIFACT = 1523
    const val CHOOSE_OR_COST_PAY_DISCARD = 1024
    const val CHOOSE_OR_COST_PAY_THREE_LIFE = 4275
    const val CHOOSE_OR_COST_PAY_MANA = 4160
    const val CHOOSE_OR_COST_PAY_BLIGHT = 15008

    const val EXILE_FIVE_OTHER_CARDS = 5500
    const val EXILE_ONE_CARD = 1117
    private const val CHOOSE_OPTIONS = 23
    private val EXILE_CARDS = mapOf(1 to EXILE_ONE_CARD, 2 to 1045, 3 to 3700)
    private val EXILE_OTHER_CARDS =
        mapOf(2 to 5499, 3 to 5501, 4 to 5498, 5 to EXILE_FIVE_OTHER_CARDS, 6 to 5503, 7 to 1926, 8 to 5502)

    private val EXILE_CREATURES = mapOf(1 to 1083, 3 to 3895)
    private val EXILE_OTHER_CREATURES = mapOf(1 to 1567)

    /** Variable payments (delve) and unsupported counts must not advertise a fixed amount. */
    fun graveyardExile(
        min: Int,
        max: Int,
        filter: GraveyardExileFilter?,
    ): Int {
        if (min != max) return CHOOSE_OPTIONS
        val prompts =
            when (filter) {
                GraveyardExileFilter.Card -> EXILE_CARDS
                GraveyardExileFilter.OtherCard -> EXILE_OTHER_CARDS
                GraveyardExileFilter.Creature -> EXILE_CREATURES
                GraveyardExileFilter.OtherCreature -> EXILE_OTHER_CREATURES
                null -> return CHOOSE_OPTIONS
            }
        return prompts[min] ?: CHOOSE_OPTIONS
    }

    /** Collect Evidence cost picker — "Exile any number of cards with total mana value N or greater." */
    const val COLLECT_EVIDENCE_COST = 12727

    /** Counter-gathering cost — "Remove two +1/+1 counters." */
    const val GATHER_TWO_P1P1_COUNTERS = 2479

    /** Counter-gathering cost — "Remove {Number} +1/+1 counters." */
    const val GATHER_P1P1_COUNTERS = 6468

    /** Counter-gathering cost — "Remove {Number} loyalty counters." */
    const val GATHER_LOYALTY_COUNTERS = 8169

    /** Counter-gathering cost — "Remove {Number} counters." */
    const val GATHER_COUNTERS = 6898

    /** Enlist attack cost — "Tap a creature for {CardId} to enlist." */
    const val ENLIST_TAP_COST = 11225

    /** Station activation cost — "Tap a creature to add charge counters equal to its power." */
    const val STATION_TAP_COST = 14726

    /** Frantic Scapegoat trigger — "Suspect one of those creatures?" */
    const val SUSPECT_ONE_OF_THOSE_CREATURES = 12761

    /** Ninjutsu activation cost — "Return an unblocked attacking creature you control to its owner's hand." */
    const val NINJUTSU_RETURN_UNBLOCKED_ATTACKER_COST = 8580

    /** Beam me up cast cost — "Return a creature you control to its owner's hand." */
    const val RETURN_CREATURE_YOU_CONTROL_COST = 1422

    /** sourceId on SelectNReq for legend rule. */
    const val SELECT_N_LEGEND_RULE_SOURCE = 15168

    /** Numeric input — "Choose X" / pay X stepper. Single observed loc key for X-cost prompts. */
    const val NUMERIC_INPUT = 51

    /** Order cards being placed on the bottom of a library. */
    const val ORDER_LIBRARY_BOTTOM = 42

    /** Order cards being placed on top of a library. */
    const val ORDER_LIBRARY_TOP = 86

    /** Divided damage allocation across already-selected targets. */
    const val DISTRIBUTE_DAMAGE = 2234

    /** Divided counter allocation across already-selected targets. */
    const val DISTRIBUTE_COUNTERS = 4051
}

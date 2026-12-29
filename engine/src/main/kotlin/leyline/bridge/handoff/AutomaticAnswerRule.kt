package leyline.bridge.handoff

/**
 * A decision the bridge answers without asking the player. Every automatic answer
 * names one rule; anything else is asked. [reason] states why no player choice is lost.
 */
enum class AutomaticAnswerRule(
    val reason: String,
) {
    /**
     * Forge's "Do you want to play X?" and Discover's cast-or-hand confirmations, which
     * Forge follows with `playSaFromPlayEffect`.
     */
    PlayEffectPrecedesOptionalCast(
        "playSaFromPlayEffect asks whether to cast immediately afterwards; asking here would repeat that question",
    ),

    /**
     * Whether to cast a card the player just picked in a play effect's optional card choice,
     * such as Svella, Ice Shaper's "you may cast a spell from among them".
     */
    OptionalPlayPicked(
        "the player picked this card to cast in a choice where picking nothing declined; asking again repeats that choice",
    ),

    /** Forge's "Cancel Search?" confirmation after the search returned fewer cards than allowed. */
    SearchSelectionSubmitted(
        "the player already submitted the search selection with fewer cards; ending the search keeps that selection",
    ),

    /** A confirmation for a cost part of the spell or ability being cast or activated. */
    CommittedCastCost(
        "the player chose this cast or activation and its costs before payment; declining would abandon a committed action",
    ),

    /** Calling heads or tails before Forge flips a coin. */
    CoinFlipCall(
        "a fair flip is won with the same chance whichever side is called; the flip and its result are shown",
    ),

    /** A mandatory choice with exactly one option the engine accepts. */
    SingleLegalOption(
        "exactly one option can be chosen; asking would offer one answer",
    ),

    /** A mandatory choice whose required count takes every option the engine accepts. */
    RequiredTakesAll(
        "the required count takes every option; asking would offer one answer",
    ),

    /** A choice whose only options are section headers, which the engine does not accept as answers. */
    NoSelectableOption(
        "no option can be chosen; Forge's section headers group options and are not answers",
    ),

    /**
     * The order of an entering permanent's own entry replacements, such as a Siege's protector
     * choice and its defense counters, or entering tapped and entering with counters.
     */
    OwnEntryReplacementOrder(
        "each of the entering permanent's own entry replacements sets a separate part of how it enters; any order gives the same permanent",
    ),

    /**
     * The order of replacement effects that are copies of one effect: the same script on
     * permanents with the same name, such as several token doublers, that never refer to
     * their own source; or one-off damage redirections with the same script and the same
     * referenced objects, such as two en-Kor shields aimed at one creature.
     */
    InterchangeableReplacementOrder(
        "every candidate is the same effect with the same result; any order gives the same outcome",
    ),

    /**
     * Forge's confirmation of an optional replacement after the player chose it, or declined
     * every candidate, in one choice among the cards whose replacements apply, such as which
     * Dredge card replaces a draw.
     */
    OptionalReplacementChosen(
        "the player already chose this replacement, or declined them all, in the card choice; this confirmation repeats it",
    ),

    /** Whether the current high bidder tops its own bid in a life-bidding round. */
    HighBidderHoldsBid(
        "topping your own high bid only raises what you pay; the bid stands and the other bidders are asked",
    ),

    /** A per-zone question of a search over the library and alternative zones. */
    SearchZonesChosen(
        "the player chose the zones to search in one zone choice; this question is part of that choice",
    ),

    /** A confirmation inside the free cast of a Paradigm copy. */
    ParadigmCopyCast(
        "the copy is cast through its own cast presentation; this confirmation is part of that cast",
    ),
}

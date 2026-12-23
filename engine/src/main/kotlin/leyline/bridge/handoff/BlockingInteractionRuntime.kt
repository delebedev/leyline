package leyline.bridge.handoff

import forge.game.GameEntity
import forge.game.card.Card
import forge.game.card.CardCollectionView

/** Shell runtime; live handles remain engine-side and never cross the session boundary. */
interface BlockingInteractionRuntime {
    /**
     * Publishes the state so far to every viewer, mid-resolution: a card copy Forge just made exists
     * before it is cast, so the cast's rename starts from an object the viewers have seen.
     */
    fun publishCardCopyCreated(copy: Card) {}

    /**
     * Waits for the player's name until it arrives or the match closes; there is no deadline.
     * Throws [java.util.concurrent.TimeoutException] when the player leaves the game first.
     */
    fun awaitCardName(interaction: BlockingInteraction.CardName): String = error("Card-name input requires an interactive runtime")

    /**
     * Waits for the player's answer. A null [timeoutMs] waits until the player answers or
     * the match closes; otherwise the prompt answers [defaultOnTimeout] at the deadline. A player who
     * leaves the game gets that default at once.
     * [awaitNumeric] and [awaitDamage] treat [timeoutMs] the same way.
     */
    fun awaitOptional(
        interaction: BlockingInteraction.Optional,
        timeoutMs: Long?,
        defaultOnTimeout: Boolean,
    ): Boolean

    /** Optional source used when the Forge card is not reachable from a zone yet. */
    fun awaitOptional(
        interaction: BlockingInteraction.Optional,
        sourceCard: Card?,
        timeoutMs: Long?,
        defaultOnTimeout: Boolean,
    ): Boolean = awaitOptional(interaction, timeoutMs, defaultOnTimeout)

    fun awaitNumeric(
        interaction: BlockingInteraction.Numeric,
        timeoutMs: Long?,
    ): Int

    /** Waits for the opening-hand actions the player takes; a runtime with no player takes the default. */
    fun awaitOpeningHandActions(
        interaction: BlockingInteraction.OpeningHandActions,
        timeoutMs: Long?,
    ): OpeningHandAnswer = interaction.defaultAnswer

    fun awaitDamage(
        interaction: BlockingInteraction.Damage,
        attacker: Card,
        blockers: CardCollectionView,
        defender: GameEntity?,
        timeoutMs: Long?,
        fallback: () -> MutableMap<Card?, Int>?,
    ): MutableMap<Card?, Int>?

    fun takeCachedDamage(
        attacker: Card,
        blockers: CardCollectionView,
    ): MutableMap<Card?, Int>?

    /**
     * Keeps [division] as [attacker]'s answer for the next [takeCachedDamage]. A null key is
     * [defender]; an attacked permanent stays keyed by itself, so it resolves to that permanent
     * when Forge later lists it among the recipients (trample over planeswalkers), and to Forge's
     * defender otherwise.
     */

    fun cacheDamage(
        attacker: Card,
        division: Map<Card?, Int>,
        defender: GameEntity?,
    ) {}
}

/** How long an optional or numeric prompt waits for its default answer when no priority timeout is configured. */
internal const val BLOCKING_PROMPT_FALLBACK_TIMEOUT_MS = 45_000L

/**
 * The deadline for an optional, numeric or damage prompt. None when the host turns the
 * prompt failsafe off ([promptDeadlines] false): the prompt waits for the player, as every
 * [InteractivePromptBridge] prompt does. Otherwise the priority window's configured
 * timeout, or [fallbackMs] when none is configured.
 */
internal fun blockingPromptTimeout(
    promptDeadlines: Boolean,
    priorityTimeoutMs: Long?,
    fallbackMs: Long,
): Long? = if (promptDeadlines) priorityTimeoutMs ?: fallbackMs else null

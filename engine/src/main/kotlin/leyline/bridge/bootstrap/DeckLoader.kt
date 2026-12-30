package leyline.bridge.bootstrap

import forge.StaticData
import forge.card.ColorSet
import forge.card.MagicColor
import forge.deck.Deck
import forge.deck.DeckRecognizer
import forge.deck.DeckRule
import forge.deck.DeckRuleColorIdentity
import forge.item.PaperCard
import leyline.domain.DeckCard
import leyline.domain.deck.DeckCards
import leyline.domain.deck.DeckSource
import forge.deck.DeckSection as ForgeDeckSection

/** Deck realization failed. Carries every failure, not just the first. */
class DeckRealizationException(
    val errors: List<String>,
) : Exception(errors.joinToString("; "))

private const val COMPANION_TAG = "leyline-companion:"

/** The card name of the companion this deck's source designates, if it designates one. */
val Deck.designatedCompanion: String?
    get() = tags.firstOrNull { it.startsWith(COMPANION_TAG) }?.removePrefix(COMPANION_TAG)

/** The only seam that turns a [DeckSource] into a Forge [Deck]. */
object DeckLoader {
    /**
     * Realize a Forge [Deck] from [source].
     *
     * [nameByGrpId] resolves grpId -> card name for [DeckSource.Cards]; unused for
     * [DeckSource.ForgeText], which already carries card names.
     */
    fun load(
        source: DeckSource,
        nameByGrpId: (Int) -> String? = { null },
    ): Deck = loadForMatch(source, nameByGrpId) { _, _, _ -> }

    internal fun loadForMatch(
        source: DeckSource,
        nameByGrpId: (Int) -> String?,
        onCard: (ForgeDeckSection, String, DeckCard) -> Unit,
    ): Deck {
        val deck =
            when (source) {
                is DeckSource.Cards -> buildFromCards(source.cards, nameByGrpId, onCard)
                is DeckSource.ForgeText -> buildFromForgeText(source.text)
            }
        circleDeckConstructionColors(deck)
        chooseAdditionalCommanderColors(deck)
        return deck
    }

    /**
     * Fill the colors a card circles "as you create your deck" (Forge `SETCOLORID`,
     * e.g. Cryptic Spires). Deck sources carry no such choice, and Forge chooses it
     * in pregame only for an AI controller, so every seat gets the deck's most
     * prominent colors: copies per color across main deck and command zone, ties in
     * WUBRG order. Cards that already carry marked colors keep them.
     */
    private fun circleDeckConstructionColors(deck: Deck) {
        val cards =
            listOf(ForgeDeckSection.Main, ForgeDeckSection.Commander)
                .mapNotNull { deck[it] }
                .flatMap { it.toFlatList() }
        val byProminence =
            MagicColor.WUBRG.sortedByDescending { color ->
                cards.count { it.rules.color.hasAnyColor(color.toInt()) }
            }
        for ((_, pool) in deck) {
            val unmarked =
                pool
                    .filter { (card, _) -> card.rules.setColorID > 0 && card.markedColors == null }
                    .map { it.key to it.value }
            for ((card, count) in unmarked) {
                val circled = ColorSet.fromMask(byProminence.take(card.rules.setColorID).fold(0) { mask, c -> mask or c.toInt() })
                pool.remove(card, count)
                pool.add(card.copyWithMarkedColors(circled), count)
            }
        }
    }

    /**
     * Choose the extra colors a commander's own deck rule lets some cards use (Forge
     * `AllowedAdditionalColor$`, e.g. Tolabow, Loch Rascal). Deck sources carry no such
     * choice, so take the colors most copies of those cards need in the main deck, then in the
     * sideboard, ties in WUBRG order, and mark the commander with them as Forge's deck
     * editor does. Forge still judges the deck.
     */
    private fun chooseAdditionalCommanderColors(deck: Deck) {
        val commanders = deck[ForgeDeckSection.Commander] ?: return
        val identity =
            commanders.fold(0) { mask, (card, _) ->
                mask or
                    card.rules.colorIdentity.color
                        .toInt()
            }
        val sections = listOf(ForgeDeckSection.Main, ForgeDeckSection.Sideboard).map { deck[it]?.toFlatList().orEmpty() }
        for ((commander, count) in commanders.map { it.key to it.value }) {
            if (commander.markedColors != null) continue
            val rule =
                DeckRule
                    .parseAll(commander)
                    .filterIsInstance<DeckRuleColorIdentity>()
                    .firstOrNull { it.isActiveFor(ForgeDeckSection.Commander) && it.hasAllowedAdditionalColorBudget() }
                    ?: continue
            // Asked with every color allowed, the rule answers only whether it covers this kind of card.
            val (main, sideboard) =
                sections.map { cards ->
                    cards
                        .filter { rule.approvesAdditionalColor(it.rules, ColorSet.WUBRG.color) }
                        .map { it.rules.colorIdentity.getMissingColors(identity.toByte()) }
                        .filter { it.countColors() in 1..rule.additionalColorCount }
                }
            val chosen =
                MagicColor.WUBRG
                    .map { it.toInt() }
                    .filter { color -> (main + sideboard).any { it.hasAnyColor(color) } }
                    .sortedWith(
                        compareByDescending<Int> { color -> main.count { it.hasAnyColor(color) } }
                            .thenByDescending { color -> sideboard.count { it.hasAnyColor(color) } },
                    ).take(rule.additionalColorCount)
                    .fold(0) { mask, color -> mask or color }
            if (chosen == 0) continue
            commanders.remove(commander, count)
            commanders.add(commander.copyWithMarkedColors(ColorSet.fromMask(chosen)), count)
        }
    }

    private fun buildFromCards(
        cards: DeckCards,
        nameByGrpId: (Int) -> String?,
        onCard: (ForgeDeckSection, String, DeckCard) -> Unit,
    ): Deck {
        val deck = Deck()
        val errors = mutableListOf<String>()

        fun place(
            section: ForgeDeckSection,
            entries: List<leyline.domain.DeckCard>,
        ) {
            for (entry in entries) {
                val name = nameByGrpId(entry.grpId)
                val card = name?.let { findPaperCard(it, null) }
                if (card == null) {
                    errors += "Unknown grpId ${entry.grpId}" + (name?.let { ": $it" } ?: "")
                    continue
                }
                deck.getOrCreate(section).add(card, entry.quantity)
                onCard(section, card.name, entry)
            }
        }

        place(ForgeDeckSection.Main, cards.mainDeck)
        place(ForgeDeckSection.Sideboard, cards.sideboard)
        place(ForgeDeckSection.Commander, cards.commandZone)
        // Forge's match setup assigns the companion from the sideboard zone. A designated
        // companion usually already sits in the sideboard; add only the missing copies.
        place(
            ForgeDeckSection.Sideboard,
            cards.companions.mapNotNull { companion ->
                val held = cards.sideboard.filter { it.grpId == companion.grpId }.sumOf { it.quantity }
                companion.copy(quantity = companion.quantity - held).takeIf { it.quantity > 0 }
            },
        )
        cards.companions.firstOrNull()?.let { companion ->
            nameByGrpId(companion.grpId)?.let { deck.tags += COMPANION_TAG + it }
        }

        if (errors.isNotEmpty()) throw DeckRealizationException(errors)
        require(deck.getOrCreate(ForgeDeckSection.Main).countAll() > 0) { "No valid cards in deck" }
        return deck
    }

    /**
     * Realize Forge/runtime decklist text via Forge's own [DeckRecognizer] instead of
     * a Leyline regex parser. No format/set/ban constraints are configured, so every
     * card resolvable in the card database recognizes as legal.
     */
    private fun buildFromForgeText(text: String): Deck {
        val deck = Deck()
        val recognizer = DeckRecognizer()
        val errors = mutableListOf<String>()
        var section = ForgeDeckSection.Main
        var parsed = 0

        for (rawLine in text.lines()) {
            val token = recognizer.recognizeLine(rawLine, section) ?: continue
            when (token.type) {
                DeckRecognizer.TokenType.DECK_SECTION_NAME -> section = forgeSectionFor(token.text) ?: section
                DeckRecognizer.TokenType.COMMENT -> {}
                DeckRecognizer.TokenType.UNKNOWN_TEXT,
                DeckRecognizer.TokenType.UNKNOWN_CARD,
                DeckRecognizer.TokenType.UNSUPPORTED_CARD,
                DeckRecognizer.TokenType.CARD_FROM_NOT_ALLOWED_SET,
                DeckRecognizer.TokenType.CARD_FROM_INVALID_SET,
                DeckRecognizer.TokenType.WARNING_MESSAGE,
                -> errors += token.text
                else ->
                    if (token.isCardTokenForDeck) {
                        deck.getOrCreate(token.tokenSection ?: section).add(token.card, token.quantity)
                        parsed += token.quantity
                    }
            }
        }

        if (errors.isNotEmpty()) throw DeckRealizationException(errors)
        require(parsed > 0) { "No valid cards found in decklist" }
        return deck
    }

    private fun forgeSectionFor(name: String): ForgeDeckSection? =
        ForgeDeckSection.values().firstOrNull { it.name.equals(name, ignoreCase = true) }

    private fun findPaperCard(
        cardName: String,
        setCode: String?,
    ): PaperCard? {
        val cardDb = StaticData.instance().commonCards

        if (!setCode.isNullOrBlank()) {
            val card = cardDb.getCard(cardName, setCode)
            if (card != null) return card
        }

        return cardDb.getCard(cardName)
    }
}

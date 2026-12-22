package leyline.match

import leyline.config.EngineSettings
import leyline.config.RuntimeMatchConfig
import leyline.domain.deck.DeckCards
import leyline.domain.deck.DeckSource
import leyline.domain.service.MatchCoordinator
import org.slf4j.LoggerFactory

/** Resolves both configured decks when the match is first created. */
internal class MatchDeckResolver(
    private val engineSettings: EngineSettings,
    private val coordinator: MatchCoordinator?,
    private val aiDeckNameOverride: () -> String?,
) {
    private val log = LoggerFactory.getLogger(MatchDeckResolver::class.java)
    private var spectatorRandomDeckPair: Pair<DeckCards, DeckCards>? = null

    fun resolve(
        config: RuntimeMatchConfig?,
        spectating: Boolean,
    ): List<DeckSource> {
        val randomDecks = spectatorRandomDecksIfEnabled(spectating)
        val opponentDeckName = aiDeckNameOverride()
        val seat1 = resolveSeat1Deck(randomDecks, config)
        return listOf(seat1, resolveSeat2Deck(randomDecks, config, opponentDeckName, seat1)) + config?.additionalAiDecks.orEmpty()
    }

    /**
     * Resolve seat 1 deck: FD stored a deckId from 612 → look it up in player.db.
     */
    private fun resolveSeat1Deck(
        randomDecks: Pair<DeckCards, DeckCards>?,
        runtimeMatchConfig: RuntimeMatchConfig?,
    ): DeckSource {
        randomDecks?.first?.let {
            log.info("Match Door: spectator seat 1 deck from random pair")
            return DeckSource.Cards(it)
        }
        runtimeMatchConfig?.seat1?.let {
            log.info("Match Door: seat 1 deck from runtime override")
            return it
        }
        val deckId = coordinator?.selectedDeckId
        if (deckId != null) {
            val cards = coordinator.resolveDeckCards(deckId)
            if (cards != null) {
                log.info("Match Door: seat 1 deck from DB deckId={}", deckId)
                return DeckSource.Cards(cards)
            }
            log.warn("Match Door: deckId {} not in DB", deckId)
        }
        // Fallback: pick first deck from DB (AI bot events don't send deckId)
        val fallback = coordinator?.resolveFirstDeckCards()
        if (fallback != null) {
            log.info("Match Door: seat 1 using fallback deck (no deckId from client)")
            return DeckSource.Cards(fallback)
        }
        error("No deck selected for seat 1 — select a deck in the Arena client before queuing")
    }

    /**
     * Resolve seat 2 (AI) deck.
     *
     * Priority:
     *   1. Pod-bot deck for the active event (Quick Draft → one of the 7 bots that
     *      drafted alongside the player). Falls through if the event has no pod.
     *   2. AI deck name from `engineSettings.aiDeck` looked up in player.db.
     *   3. Mirror seat 1's deck.
     */
    private fun resolveSeat2Deck(
        randomDecks: Pair<DeckCards, DeckCards>?,
        runtimeMatchConfig: RuntimeMatchConfig?,
        opponentDeckName: String?,
        seat1Deck: DeckSource,
    ): DeckSource {
        randomDecks?.second?.let {
            log.info("Match Door: spectator seat 2 deck from random pair")
            return DeckSource.Cards(it)
        }
        runtimeMatchConfig?.seat2?.let {
            log.info("Match Door: seat 2 deck from runtime override")
            return it
        }
        opponentDeckName?.takeIf { it.isNotBlank() }?.let { name ->
            val cards = coordinator?.resolveDeckCardsByName(name)
            if (cards != null) {
                log.info("Match Door: seat 2 deck from one-shot override name={}", name)
                return DeckSource.Cards(cards)
            }
            log.warn("Match Door: one-shot AI deck '{}' not in DB, falling back", name)
        }
        val event = coordinator?.selectedEventName
        if (event != null) {
            val podCards = coordinator.resolveOpponentDeckCards(event)
            if (podCards != null) {
                log.info("Match Door: seat 2 deck from draft pod event={}", event)
                return DeckSource.Cards(podCards)
            }
        }

        val aiDeckName = engineSettings.aiDeck
        if (aiDeckName != null && coordinator != null) {
            val cards = coordinator.resolveDeckCardsByName(aiDeckName)
            if (cards != null) {
                log.info("Match Door: seat 2 deck from DB name={}", aiDeckName)
                return DeckSource.Cards(cards)
            }
            log.warn("Match Door: AI deck '{}' not in DB, mirroring seat 1", aiDeckName)
        }
        return seat1Deck
    }

    private fun spectatorRandomDecksIfEnabled(spectating: Boolean): Pair<DeckCards, DeckCards>? {
        if (!spectating) return null
        if (!engineSettings.aiDeck.equals("random", ignoreCase = true)) return null
        return spectatorRandomDecks()
    }

    private fun spectatorRandomDecks(): Pair<DeckCards, DeckCards>? {
        spectatorRandomDeckPair?.let { return it }
        val pair = coordinator?.resolveRandomDeckCardsPair()
        spectatorRandomDeckPair = pair
        if (pair == null) log.warn("Match Door: spectator random deck pair unavailable, falling back to selected deck")
        return pair
    }
}

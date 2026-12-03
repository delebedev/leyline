package leyline.copilot

import forge.StaticData
import forge.card.CardRules
import forge.card.CardSplitType
import leyline.game.data.CardRepository
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.ZoneType
import kotlin.random.Random

/**
 * Builds the puzzle-format library lines for a hydrated snapshot.
 *
 * Without a deck list both libraries are a few filler cards. With the consulting
 * seat's deck list, that seat's library is the deck minus every card of the seat
 * the snapshot shows in another zone, in an order shuffled from the game state id
 * so a consult is reproducible. The opponent's library stays filler, sized to the
 * snapshot's library count. A library the snapshot shows empty gets no line.
 *
 * A melded permanent stands for both of its deck cards. A face-down card's identity
 * is hidden, and a card created during the game cannot be told apart from a deck card
 * of the same name; the first is reported, the second subtracts a deck copy.
 */
internal object SnapshotLibrary {
    const val FILLER_CARD = "Mountain"
    private const val FILLER_COUNT = 5

    /** Zones whose objects are the seat's cards in their current place; Limbo and Revealed repeat other objects. */
    private val SEEN_ZONES =
        setOf(ZoneType.Hand, ZoneType.Battlefield, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Stack, ZoneType.Command)

    data class Projection(
        val lines: List<String>,
        val feature: SnapshotFidelityFeature?,
    )

    fun project(
        gsm: GameStateMessage,
        consultSeat: Int,
        deckCards: List<Int>?,
        cardRepository: CardRepository,
    ): Projection {
        if (deckCards == null) {
            val filler = List(FILLER_COUNT) { FILLER_CARD }.joinToString(";")
            return Projection(listOf("humanlibrary=$filler", "ailibrary=$filler"), null)
        }
        val librarySizes =
            gsm.zonesList
                .filter { it.type == ZoneType.Library }
                .associate { it.ownerSeatId to it.objectInstanceIdsCount }
        val ours = ourLibrary(gsm, consultSeat, deckCards, cardRepository, librarySizes[consultSeat])
        val lines =
            listOf(1, 2).mapNotNull { seat ->
                val cards = if (seat == consultSeat) ours.cards else List(librarySizes[seat] ?: FILLER_COUNT) { FILLER_CARD }
                cards.takeIf { it.isNotEmpty() }?.let { "p${seat - 1}library=${it.joinToString(";")}" }
            }
        return Projection(lines, ours.feature)
    }

    private data class OurLibrary(
        val cards: List<String>,
        val feature: SnapshotFidelityFeature,
    )

    private fun ourLibrary(
        gsm: GameStateMessage,
        seat: Int,
        deckCards: List<Int>,
        cardRepository: CardRepository,
        reportedSize: Int?,
    ): OurLibrary {
        val deckNames = deckCards.map { grpId -> cardRepository.findNameByGrpId(grpId)?.let { rulesOf(it)?.name } }
        val remaining = deckNames.filterNotNull().toMutableList()
        val zoneTypes = gsm.zonesList.associate { it.zoneId to it.type }
        val seen =
            gsm.gameObjectsList.filter {
                it.ownerSeatId == seat &&
                    it.type == GameObjectType.Card &&
                    !it.isCopy &&
                    zoneTypes[it.zoneId] in SEEN_ZONES
            }
        var hidden = 0
        for (source in seen) {
            val names = cardRepository.findNameByGrpId(source.grpId)?.let(::deckNamesOf).orEmpty()
            val subtracted = names.count { remaining.remove(it) }
            if (source.isFacedown && subtracted == 0) hidden++
        }
        remaining.shuffle(Random(gsm.gameStateId))
        val unaccounted = reportedSize?.let { remaining.size - it }?.coerceAtLeast(0) ?: 0
        val padding = reportedSize?.let { it - remaining.size }?.coerceAtLeast(0) ?: 0
        val unnamed = deckNames.count { it == null }
        val cards = remaining + List(padding) { FILLER_CARD }
        val notes =
            listOfNotNull(
                "deck list minus cards seen in other zones",
                "library size unknown".takeIf { reportedSize == null },
                hidden.takeIf { it > 0 }?.let { "$it face-down cards could not be subtracted" },
                unaccounted
                    .takeIf {
                        it > 0
                    }?.let { "$it more than the library holds, kept because the cards that left it unseen are unknown" },
                padding.takeIf { it > 0 }?.let { "$it filler cards for library cards the deck list does not account for" },
                unnamed.takeIf { it > 0 }?.let { "$it deck cards Forge does not know left out" },
            )
        return OurLibrary(
            cards = cards,
            feature =
                SnapshotFidelityFeature(
                    feature = "library_contents",
                    status =
                        if (reportedSize != null &&
                            unaccounted == 0 &&
                            padding == 0 &&
                            unnamed == 0 &&
                            hidden == 0
                        ) {
                            "carried"
                        } else {
                            "unknown"
                        },
                    count = cards.size,
                    detail = notes.joinToString("; "),
                ),
        )
    }

    /** Rules for a card by any face name; null when Forge does not know the card. */
    private fun rulesOf(name: String): CardRules? = StaticData.instance().commonCards.getRules(name, true)

    /** The deck cards a seen object stands for: one, or both halves of a melded permanent. */
    private fun deckNamesOf(name: String): List<String> {
        val rules = rulesOf(name) ?: return emptyList()
        val meldedBack = rules.splitType == CardSplitType.Meld && rules.otherPart?.name == name
        return if (meldedBack && !rules.meldWith.isNullOrEmpty()) listOf(rules.name, rules.meldWith) else listOf(rules.name)
    }
}

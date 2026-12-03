package leyline.copilot

import forge.StaticData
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
 * snapshot's library count.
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
            gsm.playersList.map { it.systemSeatNumber }.ifEmpty { listOf(1, 2) }.map { seat ->
                val cards = if (seat == consultSeat) ours.cards else List(librarySizes[seat] ?: FILLER_COUNT) { FILLER_CARD }
                "p${seat - 1}library=${cards.joinToString(";")}"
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
        val deckNames = deckCards.map { grpId -> cardRepository.findNameByGrpId(grpId)?.let(::cardName) }
        val remaining = deckNames.filterNotNull().toMutableList()
        val zoneTypes = gsm.zonesList.associate { it.zoneId to it.type }
        gsm.gameObjectsList
            .filter {
                it.ownerSeatId == seat &&
                    it.type == GameObjectType.Card &&
                    !it.isCopy &&
                    zoneTypes[it.zoneId] in SEEN_ZONES
            }.mapNotNull { cardRepository.findNameByGrpId(it.grpId)?.let(::cardName) }
            .forEach { remaining.remove(it) }
        remaining.shuffle(Random(gsm.gameStateId))
        val unaccounted = reportedSize?.let { remaining.size - it }?.coerceAtLeast(0) ?: 0
        val padding = reportedSize?.let { it - remaining.size }?.coerceAtLeast(0) ?: 0
        val unnamed = deckNames.count { it == null }
        val cards = remaining + List(padding) { FILLER_CARD }
        val notes =
            listOfNotNull(
                "deck list minus cards seen in other zones",
                unaccounted
                    .takeIf {
                        it > 0
                    }?.let { "$it more than the library holds, kept because the cards that left it unseen are unknown" },
                padding.takeIf { it > 0 }?.let { "$it filler cards for library cards the deck list does not account for" },
                unnamed.takeIf { it > 0 }?.let { "$it deck cards without a known name left out" },
            )
        return OurLibrary(
            cards = cards,
            feature =
                SnapshotFidelityFeature(
                    feature = "library_contents",
                    status = if (unaccounted == 0 && padding == 0 && unnamed == 0) "carried" else "unknown",
                    count = cards.size,
                    detail = notes.joinToString("; "),
                ),
        )
    }

    /** One name per physical card, whichever face the snapshot or the deck list names. */
    private fun cardName(name: String): String =
        StaticData
            .instance()
            .commonCards
            .getRules(name, true)
            ?.name ?: name
}

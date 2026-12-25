package leyline.copilot

import forge.StaticData
import forge.card.CardRules
import forge.card.CardSplitType
import leyline.game.data.CardRepository
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.ZoneInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneType
import kotlin.random.Random

/**
 * Builds the puzzle-format library lines for a hydrated snapshot.
 *
 * Without a deck list both libraries are a few filler cards. With the consulting
 * seat's deck list, that seat's library is the deck minus every card of the seat
 * the snapshot shows in another zone, in an order shuffled from the game state id
 * so a consult is reproducible. The opponent's library stays filler, sized to the
 * snapshot's library count. Library cards the snapshot shows keep their positions,
 * deck cards beyond the library's size are left out at random, and a library the
 * snapshot shows empty gets no line.
 *
 * A melded permanent stands for both of its deck cards. A face-down card's identity
 * is hidden, and a card created during the game cannot be told apart from a deck card
 * of the same name; the first is reported, the second subtracts a deck copy.
 */
internal object SnapshotLibrary {
    const val FILLER_CARD = "Mountain"
    private const val FILLER_COUNT = 5

    /**
     * Zones whose objects are the seat's cards in their current place, including cards merged
     * under a mutated permanent (Suppressed); Limbo and Revealed repeat other objects.
     */
    private val SEEN_ZONES =
        setOf(
            ZoneType.Hand,
            ZoneType.Battlefield,
            ZoneType.Graveyard,
            ZoneType.Exile,
            ZoneType.Stack,
            ZoneType.Command,
            ZoneType.Suppressed,
        )

    data class Projection(
        val lines: List<String>,
        /** `library_contents` and `library_order` for a deck-list consult; null without a deck list. */
        val features: List<SnapshotFidelityFeature>?,
    )

    fun project(
        gsm: GameStateMessage,
        consultSeat: Int,
        deckCards: List<Int>?,
        cardRepository: CardRepository,
    ): Projection {
        // A deck list belongs to one of the two seats; any other seat consults on filler.
        if (deckCards == null || consultSeat !in 1..2) {
            val filler = List(FILLER_COUNT) { FILLER_CARD }.joinToString(";")
            return Projection(listOf("humanlibrary=$filler", "ailibrary=$filler"), null)
        }
        val libraryZones = gsm.zonesList.filter { it.type == ZoneType.Library }.associateBy { it.ownerSeatId }
        val ours = ourLibrary(gsm, consultSeat, deckCards, cardRepository, libraryZones[consultSeat])
        val librariesBySeat =
            listOf(1, 2).associateWith { seat ->
                if (seat == consultSeat) ours.cards else List(libraryZones[seat]?.objectInstanceIdsCount ?: FILLER_COUNT) { FILLER_CARD }
            }
        val lines =
            librariesBySeat.mapNotNull { (seat, cards) ->
                cards.takeIf { it.isNotEmpty() }?.let { "p${seat - 1}library=${it.joinToString(";")}" }
            }
        val fillerSeats =
            listOf(1, 2).filter { seat ->
                if (seat ==
                    consultSeat
                ) {
                    ours.padded
                } else {
                    librariesBySeat.getValue(seat).isNotEmpty()
                }
            }
        val order =
            SnapshotFidelityFeature(
                feature = "library_order",
                status = "unknown",
                count = lines.size,
                detail =
                    listOfNotNull(
                        "seat $consultSeat's library order is hidden".takeIf { ours.cards.isNotEmpty() },
                        fillerSeats.takeIf { it.isNotEmpty() }?.let { seats ->
                            "filler cards in seat ${seats.joinToString(" and seat ")}'s library"
                        },
                    ).joinToString("; ").ifEmpty { null },
            )
        return Projection(lines, listOf(ours.feature, order))
    }

    private data class OurLibrary(
        val cards: List<String>,
        val feature: SnapshotFidelityFeature,
        val padded: Boolean,
    )

    @Suppress("LongMethod") // One pass keeps the subtraction counts and the report together.
    private fun ourLibrary(
        gsm: GameStateMessage,
        seat: Int,
        deckCards: List<Int>,
        cardRepository: CardRepository,
        libraryZone: ZoneInfo?,
    ): OurLibrary {
        val deckNames = deckCards.map { grpId -> cardRepository.findNameByGrpId(grpId)?.let { rulesOf(it)?.name } }
        val remaining = deckNames.filterNotNull().toMutableList()
        val zoneTypes = gsm.zonesList.associate { it.zoneId to it.type }
        val objectsById = gsm.gameObjectsList.associateBy { it.instanceId }
        // A copy permanent keeps its own card in grpId (the copied card rides overlayGrpId);
        // isCopy objects are copies of spells, not deck cards.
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
        // Library cards the snapshot shows (a revealed top card) keep their positions, top first,
        // whether or not the deck list still holds a copy to account for them.
        val knownByPosition =
            libraryZone
                ?.objectInstanceIdsList
                ?.mapIndexedNotNull { index, iid ->
                    objectsById[iid]
                        ?.takeIf { !it.isFacedown }
                        ?.let { cardRepository.findNameByGrpId(it.grpId) }
                        ?.let { rulesOf(it)?.name }
                        ?.let { index to it }
                }.orEmpty()
                .toMap()
        val unmatchedShown = knownByPosition.values.count { !remaining.remove(it) }
        remaining.shuffle(Random(gsm.gameStateId))
        val reportedSize = libraryZone?.objectInstanceIdsCount
        val known = knownByPosition.size
        val target = reportedSize ?: maxOf(remaining.size + known, FILLER_COUNT)
        val cut = (remaining.size + known - target).coerceAtLeast(0)
        val padding = (target - remaining.size - known).coerceAtLeast(0)
        val unknownOrder = (remaining.take(remaining.size - cut) + List(padding) { FILLER_CARD }).iterator()
        val cards = List(target) { index -> knownByPosition[index] ?: unknownOrder.next() }
        val unnamed = deckNames.count { it == null }
        val notes =
            listOfNotNull(
                "deck list minus cards seen in other zones",
                known.takeIf { it > 0 }?.let { "$it shown library cards kept in place" },
                unmatchedShown.takeIf { it > 0 }?.let { "$it shown library cards the deck list does not hold" },
                "library size unknown".takeIf { reportedSize == null },
                hidden.takeIf { it > 0 }?.let { "$it face-down cards could not be subtracted" },
                cut.takeIf { it > 0 }?.let { "$it deck cards beyond the library's size left out at random" },
                padding.takeIf { it > 0 }?.let { "$it filler cards for library cards the deck list does not account for" },
                unnamed.takeIf { it > 0 }?.let { "$it deck cards Forge does not know left out" },
            )
        val exact = reportedSize != null && cut == 0 && padding == 0 && unnamed == 0 && hidden == 0 && unmatchedShown == 0
        return OurLibrary(
            cards = cards,
            feature =
                SnapshotFidelityFeature(
                    feature = "library_contents",
                    status = if (exact) "carried" else "unknown",
                    count = cards.size,
                    detail = notes.joinToString("; "),
                ),
            padded = padding > 0,
        )
    }

    /** Whether both [cardRepository] and Forge know the card, so placing it by name works. */
    fun isKnown(
        grpId: Int,
        cardRepository: CardRepository,
    ): Boolean = cardRepository.findNameByGrpId(grpId)?.let(::rulesOf) != null

    /** Rules for a card by any face name; null when Forge does not know the card. */
    private fun rulesOf(name: String): CardRules? = StaticData.instance().commonCards.getRules(name, true)

    /** The deck cards a seen object stands for: one, or both halves of a melded permanent. */
    private fun deckNamesOf(name: String): List<String> {
        val rules = rulesOf(name) ?: return emptyList()
        val meldedBack = rules.splitType == CardSplitType.Meld && rules.otherPart?.name == name
        return if (meldedBack && !rules.meldWith.isNullOrEmpty()) listOf(rules.name, rules.meldWith) else listOf(rules.name)
    }
}

package leyline.copilot

import com.google.common.collect.Multimap
import forge.game.Game
import forge.game.card.Card
import forge.game.zone.Zone
import forge.game.zone.ZoneType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

/**
 * Puzzle placement records every placed card as having entered its zone this turn.
 * [restore] keeps only the entries the GSM marks with EnteredZoneThisTurn, so
 * conditions that count this turn's arrivals see the source game's history.
 * Forge keeps that history in private zone fields; this reads them reflectively,
 * as the hydration does for the puzzle's id map.
 */
internal object SnapshotEnteredThisTurn {
    private val addedField = Zone::class.java.getDeclaredField("cardsAddedThisTurn").apply { isAccessible = true }
    private val enteredFromField = Zone::class.java.getDeclaredField("enteredFromThisTurn").apply { isAccessible = true }

    fun restore(
        gsm: GameStateMessage,
        cardsBySourceId: Map<Int, Card>,
        game: Game,
    ) {
        val enteredSourceIds =
            gsm.persistentAnnotationsList
                .filter { AnnotationType.EnteredZoneThisTurn in it.typeList }
                .flatMapTo(mutableSetOf()) { it.affectedIdsList }
        val enteredCardIds =
            cardsBySourceId
                .filterKeys { it in enteredSourceIds }
                .values
                .mapTo(mutableSetOf()) { it.id }
        for (player in game.players) {
            for (zoneType in ZoneType.entries) {
                val zone = player.getZone(zoneType) ?: continue
                @Suppress("UNCHECKED_CAST")
                (addedField.get(zone) as Multimap<*, Card>).values().removeIf { it.id !in enteredCardIds }
                @Suppress("UNCHECKED_CAST")
                (enteredFromField.get(zone) as MutableMap<Card, *>).keys.removeIf { it.id !in enteredCardIds }
            }
        }
    }
}

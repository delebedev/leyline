package leyline.copilot

import com.google.common.collect.Multimap
import forge.game.Game
import forge.game.card.Card
import forge.game.zone.Zone
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.ZoneType
import forge.game.zone.ZoneType as ForgeZoneType

/**
 * Puzzle placement records every placed card as having entered its zone this turn.
 * [restore] keeps only the arrivals the GSM marks with EnteredZoneThisTurn, each in
 * the zone that annotation names, so counts of this turn's arrivals in a zone (such
 * as Celebration's) match the source game. The origin zone of each kept arrival stays
 * as placement wrote it, so checks keyed by origin ("a creature died this turn") are
 * not restored. Forge keeps that history in private zone fields; this reads them
 * reflectively, as the hydration does for the puzzle's id map.
 */
internal object SnapshotEnteredThisTurn {
    private val addedField = Zone::class.java.getDeclaredField("cardsAddedThisTurn").apply { isAccessible = true }
    private val enteredFromField = Zone::class.java.getDeclaredField("enteredFromThisTurn").apply { isAccessible = true }

    fun restore(
        gsm: GameStateMessage,
        cardsBySourceId: Map<Int, Card>,
        game: Game,
    ) {
        val zoneTypesById = gsm.zonesList.associate { it.zoneId to forgeZoneType(it.type) }
        // An instance id keeps its id across some moves, so it can carry rows for several zones.
        val enteredZonesBySourceId =
            gsm.persistentAnnotationsList
                .filter { AnnotationType.EnteredZoneThisTurn in it.typeList }
                .flatMap { ann -> ann.affectedIdsList.map { it to zoneTypesById[ann.affectorId] } }
                .groupBy({ it.first }, { it.second })
        val enteredZonesByCardId =
            cardsBySourceId.entries
                .mapNotNull { (sourceId, card) -> enteredZonesBySourceId[sourceId]?.let { card.id to it.toSet() } }
                .toMap()
        val keep = { card: Card, zoneType: ForgeZoneType? -> zoneType in enteredZonesByCardId[card.id].orEmpty() }
        for (card in cardsBySourceId.values) {
            if (!keep(card, card.zone?.zoneType)) card.turnInZone = 0
        }
        for (player in game.players) {
            for (zoneType in ForgeZoneType.entries) {
                val zone = player.getZone(zoneType) ?: continue
                @Suppress("UNCHECKED_CAST")
                (addedField.get(zone) as Multimap<*, Card>).values().removeIf { !keep(it, zoneType) }
                @Suppress("UNCHECKED_CAST")
                (enteredFromField.get(zone) as MutableMap<Card, *>).keys.removeIf { !keep(it, zoneType) }
            }
        }
    }

    private fun forgeZoneType(type: ZoneType): ForgeZoneType? =
        ForgeZoneType.entries.firstOrNull {
            it.name ==
                type.name.substringBefore('_')
        }
}

package leyline.game.state

import forge.deck.Deck
import forge.deck.DeckSection
import forge.game.card.Card
import forge.game.player.Player
import forge.game.zone.ZoneType
import leyline.bridge.bootstrap.DeckLoader
import leyline.bridge.types.ForgeCardId
import leyline.domain.deck.DeckSource
import leyline.game.data.CardRepository

/**
 * protocol: Card.printing. Forge builds a card pool by definition and shuffles it before the deal.
 * Bind the submitted rows once, when those cards exist. Later objects (including conjured cards
 * with the same name) never inherit a printing by name. GRE instance ids can change independently.
 */
internal class DeckPrintings {
    private data class Slot(
        val seat: Int,
        val section: DeckSection,
        val name: String,
    )

    private val pending = mutableMapOf<Slot, ArrayDeque<Int>>()
    private var assigned: Map<ForgeCardId, Int> = emptyMap()

    fun clear() {
        pending.clear()
        assigned = emptyMap()
    }

    fun load(
        sources: List<DeckSource>,
        cards: CardRepository,
    ): List<Deck> {
        clear()
        return sources.mapIndexed { index, source ->
            DeckLoader.loadForMatch(source, cards::findNameByGrpId) { section, name, entry ->
                val ids = pending.getOrPut(Slot(index + 1, section, name)) { ArrayDeque() }
                repeat(entry.quantity) { ids.addLast(entry.grpId) }
            }
        }
    }

    fun bind(players: Map<Int, Player>) {
        if (pending.isEmpty()) return
        assigned =
            buildMap {
                for ((seat, player) in players) {
                    fun bindSection(
                        section: DeckSection,
                        cards: Iterable<Card>,
                    ) {
                        for (card in cards.sortedBy { it.id }) {
                            val slot = Slot(seat, section, card.paperCard?.name ?: card.name)
                            val id = pending[slot]?.removeFirstOrNull() ?: continue
                            put(ForgeCardId(card.id), id)
                        }
                    }
                    bindSection(DeckSection.Main, player.getCardsIn(ZoneType.Library))
                    bindSection(DeckSection.Commander, player.commanders)
                    val companions = player.getCardsIn(ZoneType.Command).filter { !it.isCommander }
                    bindSection(DeckSection.Sideboard, player.getCardsIn(ZoneType.Sideboard) + companions)
                }
            }
        pending.clear()
    }

    // A merged permanent retains the target's id even when another component is on top.
    operator fun get(card: Card): Int? {
        val visible = if (card.hasMergedCard()) card.topMergedCard else card
        return assigned[ForgeCardId(visible.id)]
    }
}

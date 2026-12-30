package leyline.tooling.simclient

import forge.game.card.Card
import forge.game.zone.ZoneType
import leyline.bridge.types.ForgeCardId
import leyline.game.state.GameBridge

/**
 * What Forge AI can see on [bridge]'s board, as comparable lines grouped by the part of the board
 * they describe. Hands and libraries are left out: a rebuilt board fills hidden cards by design.
 */
internal fun boardFacts(bridge: GameBridge): Map<String, Set<String>> {
    val game = bridge.getGame() ?: return emptyMap()
    val facts = sortedMapOf<String, MutableSet<String>>()

    fun note(
        part: String,
        line: String,
    ) = facts.getOrPut(part) { linkedSetOf() }.add(line)

    fun label(card: Card) = "${bridge.peekInstanceId(ForgeCardId(card.id))?.value}(${card.name})"

    game.registeredPlayers.forEachIndexed { index, player ->
        val seat = "seat ${index + 1}"
        note("life", "$seat: ${player.life}, poison ${player.poisonCounters}")
        note("floating mana", "$seat: ${player.manaPool.totalMana()}")
        note("land drops", "$seat: ${player.landsPlayedThisTurn} of ${player.maxLandPlays}")
        player.commanders.forEach {
            val current = game.getCardState(it)
            note("commanders", "$seat: ${current.name} in ${current.zone?.zoneType}")
        }
        for (zone in listOf(ZoneType.Battlefield, ZoneType.Graveyard, ZoneType.Exile)) {
            for (card in player.getCardsIn(zone)) {
                note("cards in ${zone.name.lowercase()}", "$seat: ${label(card)}")
                if (zone == ZoneType.Exile && card.mayPlay(player).isNotEmpty()) note("playable from exile", label(card))
                if (zone != ZoneType.Battlefield) continue
                note("types", "${label(card)}: ${card.type}")
                note("counters", "${label(card)}: ${card.counters}")
                note("damage", "${label(card)}: ${card.damage}")
                card.entityAttachedTo?.let { note("attachments", "${label(card)} on ${(it as? Card)?.let(::label) ?: it.name}") }
                note("tapped or sick", "${label(card)}: ${card.isTapped} ${card.isSick}")
                if (card.isCreature) note("power and toughness", "${label(card)}: ${card.netPower}/${card.netToughness}")
                note(
                    "abilities",
                    "${label(card)}: ${card.keywords.map { it.original }.sorted()} ${card.spellAbilities.size} activated, " +
                        "${card.triggers.size} triggered, ${card.staticAbilities.size} static",
                )
            }
        }
    }
    game.stack.forEach {
        note("stack", "${it.activatingPlayer?.name}: ${it.spellAbility?.hostCard?.name} ${if (it.isSpell) "spell" else "ability"}")
    }
    note(
        "combat",
        // Forge opens an empty combat where a rebuilt game may have none; neither has an attacker.
        game.combat
            ?.let { c ->
                c.attackers.map { a -> "${label(a)} blocked by ${c.getBlockers(a).orEmpty().map(::label)}" }
            }.orEmpty()
            .toString(),
    )
    return facts
}

/** Per part of the board in name order, the entries only one side has: `-` [live] only, `+` [rebuilt] only. */
internal fun boardDifferences(
    live: Map<String, Set<String>>,
    rebuilt: Map<String, Set<String>>,
): Map<String, List<String>> =
    (live.keys + rebuilt.keys)
        .sorted()
        .associateWith { part ->
            val ours = live[part].orEmpty()
            val theirs = rebuilt[part].orEmpty()
            (ours - theirs).map { "-$it" } + (theirs - ours).map { "+$it" }
        }.filterValues { it.isNotEmpty() }

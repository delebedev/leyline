package leyline.game.generator

import forge.StaticData
import forge.deck.Deck
import forge.deck.DeckSection
import forge.gamemodes.limited.BoosterDraft
import forge.gamemodes.limited.LimitedPlayerAI
import forge.gamemodes.limited.LimitedPoolType
import forge.item.PaperCard
import forge.item.generation.UnOpenedProduct

/**
 * BoosterDraft variant that constructs without going through Forge's GUI-coupled
 * `createDraft(...)` factories (which call `SGuiChoose` for set/block selection).
 *
 * Builds a pod using one booster template per round in [packSets] order.
 */
class HeadlessBoosterDraft(
    private val packSets: List<String>,
) : BoosterDraft(LimitedPoolType.Full, POD_SIZE) {
    constructor(setCode: String) : this(List(PACK_COUNT) { setCode })

    init {
        require(packSets.size == PACK_COUNT) { "A draft needs $PACK_COUNT booster rounds" }
        val suppliers = mutableMapOf<String, UnOpenedProduct>()
        for (code in packSets) {
            val supplier =
                suppliers.getOrPut(code) {
                    val booster =
                        StaticData.instance().getBoosters().get(code)
                            ?: error("No booster template for set: $code")
                    UnOpenedProduct(booster)
                }
            product.add(supplier)
        }
        initializeBoosters()
    }

    /** Card list currently offered to the local (seat 0) player; empty when no pack to choose. */
    fun currentPackPaperCards(): List<PaperCard> = nextChoice()?.toFlatList() ?: emptyList()

    // Every pod supplies its own basic-land edition to deck construction.
    override fun getComputerDecks(): Array<Deck> =
        opposingPlayers
            .map { (it as LimitedPlayerAI).buildDeck(packSets.first()) }
            .toTypedArray()

    /** Final 7 bot decks (seat 1..7). Computer-built once at draft completion. */
    fun computerDeckMains(): List<Deck> = getComputerDecks().toList()

    /** Local player pool — every card the human chose, in pick order. */
    fun localPlayerPool(): List<PaperCard> = humanPlayer.deck.getOrCreate(DeckSection.Sideboard).toFlatList()

    fun chooseLocally(card: PaperCard): Boolean = setChoice(card, DeckSection.Sideboard)

    companion object {
        const val POD_SIZE = 8
        const val PACK_COUNT = 3
    }
}

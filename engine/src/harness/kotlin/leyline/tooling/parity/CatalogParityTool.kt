package leyline.tooling.parity

import forge.StaticData
import forge.ai.simulation.AiCardLists
import forge.card.CardAiHints
import leyline.bridge.bootstrap.CoreCatalog
import leyline.bridge.bootstrap.GameBootstrap
import leyline.game.data.ForgeCardRepository
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.MatchServiceToClientMessage
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import kotlin.system.exitProcess

/**
 * Checks that a match plays the same after either catalog load: Forge's desktop
 * model ([GameBootstrap.initializeCardDatabase]) or Forge's core modules
 * ([CoreCatalog.initialize]). Each load is JVM-wide, so each `play` runs in its
 * own JVM; the `catalogParity` Gradle task runs them and `compare`.
 *
 * ```
 * index <file>                     write the catalog identity index (desktop-model load)
 * play <desktop|core> <index> <dir> [reversed]  play [GAMES] in order (or reversed) and write one frame file per game
 * compare <dirA> <dirB>...         compare dirA with each later directory; exit 1 on a difference
 * ```
 *
 * Both `play` loads read cards lazily and resolve identities through the index,
 * as an embedding host does. A seeded game must not depend on the games its JVM
 * played before it, so a `reversed` run must give the same frames per game.
 */
fun main(args: Array<String>) {
    when (args.firstOrNull()) {
        "index" -> {
            GameBootstrap.initializeCardDatabase(quiet = true)
            val index = File(args[1]).absoluteFile.also { it.parentFile.mkdirs() }
            ForgeCardRepository.writeCatalogIndex(index.toPath(), INDEX_DIGEST)
        }
        "play" -> play(args[1], File(args[2]), File(args[3]), reversed = args.getOrNull(4) == "reversed")
        "compare" -> if (!args.drop(2).map { compare(File(args[1]), File(it)) }.all { it }) exitProcess(1)
        else -> error("usage: index <file> | play <desktop|core> <index> <dir> [reversed] | compare <dirA> <dirB>...")
    }
    exitProcess(0)
}

/** Decks from `data/decks`, a commander variant, a puzzle, and Forge AI on both seats. */
val GAMES =
    listOf(
        ParityGame("red-vs-green", 11, "Red aggro", "Green elves"),
        ParityGame("black-vs-stompy", 12, "Black aggro", "Green stompy"),
        ParityGame("burn-vs-tempo", 13, "mono-r-burn", "Pauper Blue Tempo"),
        ParityGame("stompy-vs-sacrifice", 14, "Pauper Green Stompy", "Pauper Black Sacrifice"),
        ParityGame("jeskai-vs-control", 15, "26-03-15-jeskai-luis-v-822304", "26-05-31-4-5c-control-nicola-panza-853305"),
        ParityGame("elementals-vs-lands", 16, "User ECL Elementals", "User MonoG Lands"),
        ParityGame("brawl", 17, "Brawl Arabella", "Brawl Arabella", variant = "brawl"),
        ParityGame("puzzle-bolt-face", 18, puzzle = "bolt-face"),
        ParityGame("ai-elves-vs-burn", 19, "Green elves", "Pauper Red Burn", spectator = true),
        ParityGame(
            "ai-doomsday-vs-tokens",
            20,
            "26-05-29-superior-doomsday-tyler-fritz-852980",
            "26-05-09-mono-w-tokens-max-florian-l-844019",
            spectator = true,
        ),
    )

// Stands in for the packaged resource archive digest; both JVMs read the same resources.
private const val INDEX_DIGEST = "0000000000000000000000000000000000000000000000000000000000000000"

private fun play(
    load: String,
    index: File,
    out: File,
    reversed: Boolean,
) {
    when (load) {
        "desktop" -> GameBootstrap.initializeCardDatabase(quiet = true, lazyCards = true)
        "core" -> CoreCatalog.initialize(quiet = true, lazyCards = true)
        else -> error("unknown catalog load: $load")
    }
    checkAiDeckCards(load)
    val games = ParityGames(ForgeCardRepository.open(index.toPath(), INDEX_DIGEST), File("").absoluteFile)
    out.mkdirs()
    for (game in if (reversed) GAMES.reversed() else GAMES) {
        val started = System.currentTimeMillis()
        val run = games.play(game)
        DataOutputStream(File(out, "${game.name}.frames").outputStream().buffered()).use { stream ->
            for (frame in run.frames) {
                stream.writeInt(frame.size)
                stream.write(frame)
            }
        }
        println("$load ${game.name}: ${run.outcome}, ${run.frames.size} frames, ${System.currentTimeMillis() - started} ms")
    }
    // Leyline never names it after the core load; Forge's human-seat classes still read
    // their preferences through it during play.
    println("$load: forge.model.FModel loaded=${loaded("forge.model.FModel")}")
}

/**
 * Games run without Forge's Flat Monte Carlo search, so neither load may keep the cards only that search plays in
 * AI-built decks. The first check proves that the card is one of them, so an unread list cannot pass.
 */
private fun checkAiDeckCards(load: String) {
    check(AiCardLists.isFlatMcPlayable(FLAT_MC_CARD)) { "$load: the AI card roles do not list $FLAT_MC_CARD" }
    val rules =
        StaticData
            .instance()
            .commonCards
            .getCard(FLAT_MC_CARD)
            .rules
    check(CardAiHints.isRemovedFromAiDecks(rules)) { "$load: AI-built decks keep $FLAT_MC_CARD" }
}

// Marked AI:RemoveDeck:All in its script, and a card the Flat Monte Carlo search plays.
private const val FLAT_MC_CARD = "Gitaxian Probe"

/** Whether the application class loader has loaded [name], without loading it. */
private fun loaded(name: String): Boolean {
    val findLoadedClass = ClassLoader::class.java.getDeclaredMethod("findLoadedClass", String::class.java)
    findLoadedClass.isAccessible = true
    return findLoadedClass.invoke(ClassLoader.getSystemClassLoader(), name) != null
}

private fun readFrames(file: File): List<ByteArray> =
    DataInputStream(file.inputStream().buffered()).use { stream ->
        buildList {
            while (true) {
                val size =
                    try {
                        stream.readInt()
                    } catch (_: EOFException) {
                        break
                    }
                add(ByteArray(size).also(stream::readFully))
            }
        }
    }

/** Compares frame streams game by game; frames must match byte for byte. */
private fun compare(
    a: File,
    b: File,
): Boolean {
    var same = true
    for (game in GAMES) {
        val left = readFrames(File(a, "${game.name}.frames"))
        val right = readFrames(File(b, "${game.name}.frames"))
        val first = (0 until maxOf(left.size, right.size)).firstOrNull { !(left.getOrNull(it) contentEquals right.getOrNull(it)) }
        if (first == null) {
            println("${game.name}: identical, ${left.size} frames, ${left.sumOf { it.size }} bytes")
            continue
        }
        same = false
        println("${game.name}: differs at frame $first of ${left.size}/${right.size}")
        println("--- ${a.name}\n${left.getOrNull(first)?.let(::describe) ?: "<end>"}")
        println("--- ${b.name}\n${right.getOrNull(first)?.let(::describe) ?: "<end>"}")
    }
    return same
}

private fun describe(frame: ByteArray): String {
    val message = MatchServiceToClientMessage.parseFrom(frame)
    val gre = message.greToClientEvent.greToClientMessagesList
    return if (gre.isEmpty()) message.toString() else gre.joinToString("\n", transform = GREToClientMessage::toString)
}

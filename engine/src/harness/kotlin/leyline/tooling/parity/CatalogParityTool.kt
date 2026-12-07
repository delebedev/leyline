package leyline.tooling.parity

import leyline.bridge.bootstrap.CoreCatalog
import leyline.bridge.bootstrap.GameBootstrap
import leyline.game.data.ForgeCardRepository
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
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
 * play <desktop|core> <index> <dir>  play [GAMES] and write one frame file per game
 * compare <dirA> <dirB>...         compare dirA with each later directory; exit 1 on a difference
 * ```
 *
 * Both `play` loads read cards lazily and resolve identities through the index,
 * as an embedding host does.
 */
fun main(args: Array<String>) {
    when (args.firstOrNull()) {
        "index" -> {
            GameBootstrap.initializeCardDatabase(quiet = true)
            val index = File(args[1]).absoluteFile.also { it.parentFile.mkdirs() }
            ForgeCardRepository.writeCatalogIndex(index.toPath(), INDEX_DIGEST)
        }
        "play" -> play(args[1], File(args[2]), File(args[3]))
        "compare" -> if (!args.drop(2).map { compare(File(args[1]), File(it)) }.all { it }) exitProcess(1)
        else -> error("usage: index <file> | play <desktop|core> <index> <dir> | compare <dirA> <dirB>...")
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
) {
    when (load) {
        "desktop" -> GameBootstrap.initializeCardDatabase(quiet = true, lazyCards = true)
        "core" -> CoreCatalog.initialize(quiet = true, lazyCards = true)
        else -> error("unknown catalog load: $load")
    }
    val games = ParityGames(ForgeCardRepository.open(index.toPath(), INDEX_DIGEST), File("").absoluteFile)
    out.mkdirs()
    for (game in GAMES) {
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

/**
 * Compares frame streams game by game. Frames must match byte for byte, except
 * for the order of annotations within one game-state message and the ids that
 * order assigns: Forge fires some simultaneous events in hash order, which
 * changes between runs of the same load. Any other difference fails.
 */
private fun compare(
    a: File,
    b: File,
): Boolean {
    var same = true
    for (game in GAMES) {
        val left = readFrames(File(a, "${game.name}.frames"))
        val right = readFrames(File(b, "${game.name}.frames"))
        val exact = left.size == right.size && left.indices.all { left[it].contentEquals(right[it]) }
        if (exact) {
            println("${game.name}: identical, ${left.size} frames, ${left.sumOf { it.size }} bytes")
            continue
        }
        val reordered = left.indices.filter { it < right.size && !left[it].contentEquals(right[it]) }
        val l = Normalizer()
        val r = Normalizer()
        val first = (0 until maxOf(left.size, right.size)).firstOrNull { l.frame(left.getOrNull(it)) != r.frame(right.getOrNull(it)) }
        if (first == null) {
            println("${game.name}: identical up to annotation order and ids in frames $reordered, ${left.size} frames")
            continue
        }
        same = false
        println("${game.name}: differs at frame $first of ${left.size}/${right.size}")
        println("--- ${a.name}\n${left.getOrNull(first)?.let(::describe) ?: "<end>"}")
        println("--- ${b.name}\n${right.getOrNull(first)?.let(::describe) ?: "<end>"}")
    }
    return same
}

/**
 * Puts one game's frames in a canonical form: annotations in each game-state
 * message sorted and without ids, and deleted persistent annotations named by
 * their content, since ids follow the order annotations were created in.
 */
private class Normalizer {
    private val persistent = HashMap<Int, String>()

    /** The canonical frame, and the content of the persistent annotations each of its messages deletes. */
    fun frame(frame: ByteArray?): Pair<MatchServiceToClientMessage, List<List<String>>>? {
        if (frame == null) return null
        val message = MatchServiceToClientMessage.parseFrom(frame).toBuilder()
        val deletions = ArrayList<List<String>>()
        for (gre in message.greToClientEventBuilder.greToClientMessagesBuilderList) {
            if (!gre.hasGameStateMessage()) continue
            val state = gre.gameStateMessageBuilder
            deletions.add(state.diffDeletedPersistentAnnotationIdsList.map { persistent[it] ?: "unknown $it" }.sorted())
            state.persistentAnnotationsList.forEach { persistent[it.id] = key(it) }
            val annotations = canonical(state.annotationsList)
            val kept = canonical(state.persistentAnnotationsList)
            state.clearAnnotations().addAllAnnotations(annotations)
            state.clearPersistentAnnotations().addAllPersistentAnnotations(kept)
            state.clearDiffDeletedPersistentAnnotationIds()
        }
        return message.build() to deletions
    }

    private fun canonical(annotations: List<AnnotationInfo>): List<AnnotationInfo> =
        annotations
            .map {
                it
                    .toBuilder()
                    .clearId()
                    .clearAffectedIds()
                    .addAllAffectedIds(
                        it.affectedIdsList.sorted(),
                    ).build()
            }.sortedBy(::key)

    private fun key(annotation: AnnotationInfo): String =
        annotation
            .toBuilder()
            .clearId()
            .clearAffectedIds()
            .addAllAffectedIds(
                annotation.affectedIdsList.sorted(),
            ).build()
            .toByteString()
            .toStringUtf8()
}

private fun describe(frame: ByteArray): String {
    val message = MatchServiceToClientMessage.parseFrom(frame)
    val gre = message.greToClientEvent.greToClientMessagesList
    return if (gre.isEmpty()) message.toString() else gre.joinToString("\n", transform = GREToClientMessage::toString)
}

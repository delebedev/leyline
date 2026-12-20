package leyline.infra

import io.netty.bootstrap.ServerBootstrap
import io.netty.channel.Channel
import io.netty.channel.ChannelInitializer
import io.netty.channel.ChannelOption
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.SocketChannel
import io.netty.channel.socket.nio.NioServerSocketChannel
import io.netty.handler.ssl.SslContext
import io.netty.handler.ssl.SslContextBuilder
import io.netty.pkitesting.CertificateBuilder
import leyline.DevCheck
import leyline.bridge.bootstrap.DeckLoader
import leyline.bridge.bootstrap.DeckRealizationException
import leyline.bridge.bootstrap.FormatService
import leyline.bridge.bootstrap.GameBootstrap
import leyline.config.EngineSettings
import leyline.config.RuntimeMatchConfigRegistry
import leyline.debug.DebugSinkAdapter
import leyline.domain.CollationPool
import leyline.domain.DeckCard
import leyline.domain.PlayerId
import leyline.domain.deck.DeckCards
import leyline.domain.deck.DeckSource
import leyline.domain.service.CollectionService
import leyline.domain.service.CourseService
import leyline.domain.service.DraftService
import leyline.domain.service.GeneratedPool
import leyline.domain.service.MatchCoordinator
import leyline.domain.service.MatchmakingService
import leyline.domain.service.RepositoryMatchCoordinator
import leyline.game.data.CardRepository
import leyline.game.generator.ForgeBoosterDraftDriver
import leyline.game.generator.PuzzleLibrary
import leyline.game.generator.PuzzleSource
import leyline.game.generator.SealedPoolGenerator
import leyline.infra.persistence.SqlitePlayerStore
import leyline.native.frontdoor.FrontDoorBootstrapData
import leyline.native.frontdoor.FrontDoorHandler
import leyline.native.frontdoor.service.PlayerService
import leyline.native.frontdoor.wire.FdEnvelope
import leyline.native.frontdoor.wire.FdResponseWriter
import leyline.native.matchdoor.NativeMatchDoorBootstrap
import leyline.native.protocol.ClientFrameDecoder
import org.slf4j.LoggerFactory
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Client-compatible TLS TCP server — local mode only.
 *
 * Cross-BC state (deck/event selection, deck resolution, match results) flows through
 * [RepositoryMatchCoordinator] — both doors receive the same instance.
 *
 * Both doors share the same 6-byte header framing (see [ClientFrameDecoder]).
 */
class LeylineServer(
    private val bindAddress: String,
    private val frontDoorPort: Int,
    private val matchDoorPort: Int,
    /** TLS cert+key (PEM). Falls back to self-signed if both null. Needed when client validates certs (UnityTls). */
    private val tlsFiles: Pair<File?, File?> = null to null,
    /** Resolved engine behavior settings (timing, match defaults, diagnostics). */
    private val engineSettings: EngineSettings,
    /** Resolved puzzle library root (content root). */
    private val puzzlesDir: File,
    /** External hostname for MatchCreated push (client connects here for MD). Defaults to localhost. */
    private val externalHost: String,
    /** Card data repository — passed to MatchConnection for grpId↔name lookups. */
    val cardRepo: CardRepository,
    /** Resolved player database file (may not exist yet — startLocal handles missing DB). */
    private val playerDbFile: File,
    private val sessionJournalFile: File,
) {
    private val log = LoggerFactory.getLogger(LeylineServer::class.java)

    /** Hardcoded player ID — matches seed-db. */
    private val playerId = "9da3ee9f-0d6a-4b18-a3e0-c9e315d2475b"

    private val bossGroup = MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory())
    private val workerGroup = MultiThreadIoEventLoopGroup(NioIoHandler.newFactory())

    @Volatile private var frontDoorChannel: Channel? = null

    @Volatile private var matchDoorChannel: Channel? = null

    // --- Debug infrastructure (wired in start()) ---
    val debugSink = DebugSinkAdapter()
    val puzzleLibrary = PuzzleLibrary(puzzlesDir)

    /** Runtime puzzle path — set via debug API, read by PuzzleHandler and createMatchId(). */
    val runtimePuzzle = AtomicReference<String?>(null)
    val runtimeMatchConfigs = RuntimeMatchConfigRegistry()

    /** One-shot seat-2 (AI) deck override by name — set via POST /api/ai-deck, consumed per match. */
    val aiDeckOverride = AtomicReference<String?>(null)

    /** Health probe: true when both server channels are bound and active. */
    fun isHealthy(): Boolean {
        val fd = frontDoorChannel
        val md = matchDoorChannel
        return fd != null && fd.isActive && md != null && md.isActive
    }

    fun start() {
        // Initialize dev-time strict checking from config
        DevCheck.init(engineSettings.dev.strict, engineSettings.dev.strictPass)

        // Load the engine card DB on a background thread — the server accepts connections
        // immediately while the ~2s card parse runs. A catalog reader that arrives first
        // runs the same load itself; later readers wait for it, and see its failure.
        GameBootstrap.loadCardDatabaseOnDemand()
        Thread({ GameBootstrap.initializeCardDatabase() }, "forge-init").apply {
            isDaemon = true
            setUncaughtExceptionHandler { _, e ->
                log.error("Card DB init failed — server is listening but match creation will fail", e)
            }
            start()
        }

        val ssl = buildSslContext()
        startLocal(ssl, ssl)
    }

    private fun buildSslContext(): SslContext =
        if (tlsFiles.first != null && tlsFiles.second != null) {
            log.info("Loading TLS cert={} key={}", tlsFiles.first, tlsFiles.second)
            SslContextBuilder.forServer(tlsFiles.first, tlsFiles.second).build()
        } else {
            log.info("Using self-signed TLS certificate")
            val certificate =
                CertificateBuilder()
                    .subject("CN=localhost")
                    .addSanDnsName("localhost")
                    .addExtendedKeyUsageServerAuth()
                    .setIsCertificateAuthority(true)
                    .buildSelfSigned()
            SslContextBuilder.forServer(certificate.keyPair.private, certificate.certificate).build()
        }

    private fun startLocal(
        fdSsl: SslContext,
        mdSsl: SslContext,
    ) {
        // Always use the persistent player database: create the file and schema
        // when missing. The former in-memory fallback never worked (each pooled
        // SQLite `:memory:` connection is a separate empty database) and blocked
        // fresh state paths such as additional instances.
        playerDbFile.parentFile?.mkdirs()
        if (!playerDbFile.exists()) {
            log.info("No player.db — creating a fresh persistent database")
        }
        val db =
            org.jetbrains.exposed.v1.jdbc.Database.connect(
                "jdbc:sqlite:${playerDbFile.absolutePath}",
                "org.sqlite.JDBC",
            )
        val store = SqlitePlayerStore(db)
        store.createTables()
        val pid = PlayerId(playerId)
        store.ensurePlayer(pid, "Player")
        val playerService = PlayerService(store)
        val sealedPoolGen = SealedPoolGenerator(cardRepo::findGrpIdByName)
        val courseService =
            CourseService(store) { setCode ->
                val pool = sealedPoolGen.generate(setCode)
                GeneratedPool(
                    cards = pool.grpIds,
                    byCollation = listOf(CollationPool(pool.collationId, pool.grpIds)),
                    collationId = pool.collationId,
                )
            }
        val draftRepo = store.asDraftSessionRepository()
        val forgeDriver =
            ForgeBoosterDraftDriver(cardRepo::findGrpIdByName)
        val draftService = DraftService(draftRepo, forgeDriver, courseService)
        draftService.discardIncompleteSessions()
        val validateDeck = buildDeckValidator(cardRepo::findNameByGrpId)
        val matchmakingService =
            MatchmakingService(
                store,
                externalHost,
                matchDoorPort,
                validateDeck = validateDeck,
                matchIdFactory = ::createMatchId,
            )
        val writer = FdResponseWriter()
        val bootstrapData = FrontDoorBootstrapData.loadFromClasspath()

        val coordinator =
            RepositoryMatchCoordinator(
                playerId = pid,
                decks = store,
                courseService = courseService,
                draftRepo = draftRepo,
            )
        frontDoorChannel =
            bindServer(fdSsl, frontDoorPort) { ch ->
                ch.pipeline().addLast("frameDecoder", ClientFrameDecoder())
                ch.pipeline().addLast(
                    "handler",
                    FrontDoorHandler(
                        playerId = pid,
                        deckRepository = store,
                        playerService = playerService,
                        matchmaking = matchmakingService,
                        collectionService = CollectionService { cardRepo.findAllGrpIds() },
                        courseService = courseService,
                        draftService = draftService,
                        writer = writer,
                        bootstrapData = bootstrapData,
                        coordinator = coordinator,
                        boardCommanders = ::puzzleCommanders,
                    ),
                )
            }
        log.info("Client Front Door listening on {}:{}", bindAddress, frontDoorPort)

        matchDoorChannel = bindMatchDoor(mdSsl, coordinator)
    }

    /** The runtime puzzle the next match of [eventName] starts from, if any. */
    private fun runtimePuzzleFor(eventName: String): String? {
        // Puzzle runs are inferred from runtime puzzle injection because Arena
        // currently has no distinct Front Door event for "this is a puzzle".
        val puzzleEvent = eventName == "SparkyStarterDeckDuel" || eventName == "AIBotMatch"
        return runtimePuzzle.get()?.takeIf { puzzleEvent }
    }

    /** A puzzle board's commanders decide the match-created push, even when it has none. */
    private fun puzzleCommanders(eventName: String): FdEnvelope.SeatCommanders? {
        val puzzle = runtimePuzzleFor(eventName)?.let(puzzleLibrary::find) ?: return null
        val names = PuzzleSource.commanderNames(puzzle.content)

        fun grpIds(cards: List<String>) =
            cards.mapNotNull { name ->
                cardRepo.findGrpIdByName(name).also { if (it == null) log.warn("Puzzle commander not in the card database: {}", name) }
            }
        return FdEnvelope.SeatCommanders(seat1 = grpIds(names.human), seat2 = grpIds(names.ai))
    }

    private fun createMatchId(eventName: String): String {
        val puzzle = runtimePuzzleFor(eventName)
        val matchId = UUID.randomUUID().toString()
        val source = if (puzzle != null) "puzzle" else "leyline"
        val puzzleRef = if (source == "puzzle") File(puzzle).nameWithoutExtension else null
        ScrySessionJournal.record(
            journalPath = sessionJournalFile.toPath(),
            matchId = matchId,
            source = source,
            eventName = eventName,
            puzzleRef = puzzleRef,
        )
        return matchId
    }

    private fun bindMatchDoor(
        mdSsl: SslContext,
        coordinator: MatchCoordinator,
    ): Channel {
        val ch =
            NativeMatchDoorBootstrap.bind(
                bossGroup = bossGroup,
                workerGroup = workerGroup,
                ssl = mdSsl,
                bindAddress = bindAddress,
                port = matchDoorPort,
                engineSettings = engineSettings,
                puzzlesDir = puzzlesDir,
                coordinator = coordinator,
                cardRepository = cardRepo,
                debugSink = debugSink,
                puzzleIdentity = { runtimePuzzle.get() },
                runtimeMatchConfigs = runtimeMatchConfigs,
                aiDeckNameOverride = { aiDeckOverride.getAndSet(null) },
            )
        log.info("Client Match Door listening on {}:{}", bindAddress, matchDoorPort)
        return ch
    }

    fun stop() {
        log.info("Shutting down client server")
        frontDoorChannel?.close()?.sync()
        matchDoorChannel?.close()?.sync()
        workerGroup.shutdownGracefully()
        bossGroup.shutdownGracefully()
    }

    /**
     * Compose DeckLoader + FormatService into a single validation lambda.
     * Returns null if legal, error string if illegal. Keeps engine deps behind the native composition layer.
     *
     * Always realizes through [DeckLoader] rather than short-circuiting on an empty
     * [mainDeck]/[sideboard]: a deck that fails to realize is illegal, not unvalidated —
     * treating it as legal here would let matchmaking succeed and defer the failure to
     * the later match launch.
     */
    private fun buildDeckValidator(nameByGrpId: (Int) -> String?): (List<DeckCard>, List<DeckCard>, String) -> String? =
        { mainDeck, sideboard, formatId ->
            try {
                val forgeDeck = DeckLoader.load(DeckSource.Cards(DeckCards(mainDeck, sideboard)), nameByGrpId)
                FormatService.validateDeck(forgeDeck, formatId)
            } catch (e: DeckRealizationException) {
                e.errors.joinToString("; ")
            } catch (e: IllegalArgumentException) {
                e.message ?: "empty deck"
            }
        }

    private fun bindServer(
        sslCtx: SslContext,
        port: Int,
        initChannel: (SocketChannel) -> Unit,
    ): Channel {
        val bootstrap =
            ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel::class.java)
                .childHandler(
                    object : ChannelInitializer<SocketChannel>() {
                        override fun initChannel(ch: SocketChannel) {
                            ch.pipeline().addFirst("ssl", sslCtx.newHandler(ch.alloc()))
                            initChannel(ch)
                        }
                    },
                ).option(ChannelOption.SO_BACKLOG, 128)
                .childOption(ChannelOption.SO_KEEPALIVE, true)

        return bootstrap.bind(bindAddress, port).sync().channel()
    }
}

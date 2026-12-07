package leyline.bridge.bootstrap

import forge.game.GameFormat
import forge.gui.GuiBase
import forge.util.Lang
import forge.util.Localizer
import leyline.bridge.forge.HeadlessGuiBase
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

/**
 * The JVM-wide Forge catalog the match runtime reads: card and token scripts in
 * `StaticData.instance()`, the formats [FormatService] resolves, localization and
 * the headless GUI interface Forge's constants and the human seat read.
 *
 * Two loads fill it, and the first one wins for the life of the JVM:
 * - [GameBootstrap.initializeCardDatabase]: Forge's desktop model, for JVM hosts;
 * - [CoreCatalog.initialize]: Forge's core modules only, for hosts that must not
 *   reach the desktop model.
 *
 * Runtime code calls [awaitLoaded] and never starts a load itself, so nothing it
 * reaches depends on which load the host chose.
 */
object ForgeCatalog {
    private val lock = Any()

    @Volatile private var load: CompletableFuture<GameFormat.Collection>? = null

    @Volatile private var onDemand: (() -> Unit)? = null

    @Volatile private var localized = false

    /** Formats the catalog was loaded with. */
    val formats: GameFormat.Collection get() = awaitLoaded()

    /**
     * Blocks until the catalog is loaded and returns its formats. With no load
     * started, runs the on-demand load a JVM host installed through
     * [GameBootstrap.loadCardDatabaseOnDemand]; without one, fails.
     */
    fun awaitLoaded(): GameFormat.Collection {
        val pending =
            load ?: onDemand?.let {
                it()
                load
            } ?: error("Forge catalog is not loaded: call GameBootstrap.initializeCardDatabase or CoreCatalog.initialize first")
        return try {
            pending.join()
        } catch (e: CompletionException) {
            throw IllegalStateException("Card DB init failed", e.cause ?: e)
        }
    }

    /**
     * Runs [loader] if no load has started, otherwise waits for the one that has.
     * The caller that runs [loader] sees its exception unwrapped; later callers
     * see it wrapped by [awaitLoaded].
     */
    internal fun load(loader: () -> GameFormat.Collection) {
        val owned =
            synchronized(lock) {
                if (load != null) null else CompletableFuture<GameFormat.Collection>().also { load = it }
            }
        if (owned == null) {
            awaitLoaded()
            return
        }
        try {
            owned.complete(loader())
        } catch (e: Throwable) {
            owned.completeExceptionally(e)
            throw e
        }
    }

    internal fun loadOnDemand(loader: () -> Unit) {
        onDemand = loader
    }

    /** Initializes Forge's language tables; game type names read them during class initialization. */
    fun initializeLocalization() {
        if (localized) return
        synchronized(lock) {
            if (localized) return
            Lang.createInstance(LANGUAGE)
            Localizer.getInstance().initialize(
                LANGUAGE,
                resolveForgeResource("forge-gui/res/languages") { Files.isDirectory(it) }.toString(),
            )
            localized = true
        }
    }

    /** Installs the headless GUI interface; Forge's constants read the resource root from it. */
    internal fun ensureGuiBase() {
        if (GuiBase.getInterface() == null) {
            GuiBase.setInterface(HeadlessGuiBase(resolveAssetsDir().toString()))
        }
    }

    private fun resolveAssetsDir(): Path = resolveForgeResource("forge-gui") { Files.isDirectory(it.resolve("res")) }

    internal const val LANGUAGE = "en-US"
}

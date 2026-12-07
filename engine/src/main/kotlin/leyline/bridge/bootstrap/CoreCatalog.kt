package leyline.bridge.bootstrap

import forge.CardStorageReader
import forge.ImageKeys
import forge.MulliganDefs
import forge.StaticData
import forge.ai.AiProfileUtil
import forge.ai.simulation.AiCardLists
import forge.ai.simulation.ComboCatalog
import forge.card.CardAiHints
import forge.card.CardDb
import forge.card.CardType
import forge.game.GameFormat
import forge.game.card.CardUtil
import forge.game.spellability.Spell
import forge.localinstance.properties.ForgeConstants
import forge.util.CardTranslation
import forge.util.FileSection
import forge.util.FileUtil
import java.io.File

/**
 * Loads [ForgeCatalog] through Forge's core modules only, without Forge's desktop
 * model (`FModel`), so a host that compiles only statically reachable code can
 * run the match runtime. It reads what the runtime uses: type lists, the
 * non-stacking keyword list, localization, editions and block data, card and
 * token scripts, formats, AI profiles and AI card lists.
 *
 * Every value matches what [GameBootstrap.initializeCardDatabase] sets from
 * Forge's default preferences and Leyline's overrides, so a seeded game plays
 * the same after either load. Desktop-only state (preferences files, deck and
 * card-view preferences, profile directories, deck-generation matrices) is not
 * loaded; the runtime does not read it. Paths come from Forge's constants, which
 * resolve the resource root from the headless GUI interface this installs.
 */
object CoreCatalog {
    /** First load wins for the JVM, as with [GameBootstrap.initializeCardDatabase]. */
    fun initialize(
        quiet: Boolean = false,
        lazyCards: Boolean = false,
    ) {
        if (quiet) CardDb.quietInit = true
        ForgeCatalog.load { load(lazyCards) }
    }

    private fun load(lazyCards: Boolean): GameFormat.Collection {
        ForgeCatalog.ensureGuiBase()
        ImageKeys.initializeDirs(
            ForgeConstants.CACHE_CARD_PICS_DIR,
            ForgeConstants.CACHE_CARD_PICS_SUBDIR,
            ForgeConstants.CACHE_TOKEN_PICS_DIR,
            ForgeConstants.CACHE_ICON_PICS_DIR,
            ForgeConstants.CACHE_BOOSTER_PICS_DIR,
            ForgeConstants.CACHE_FATPACK_PICS_DIR,
            ForgeConstants.CACHE_BOOSTERBOX_PICS_DIR,
            ForgeConstants.CACHE_PRECON_PICS_DIR,
            ForgeConstants.CACHE_TOURNAMENTPACK_PICS_DIR,
        )
        ForgeCatalog.initializeLocalization()
        loadTypesAndKeywords()

        val cards = CardStorageReader(ForgeConstants.CARD_DATA_DIR, null, lazyCards)
        val tokens = CardStorageReader(ForgeConstants.TOKEN_DATA_DIR, null, false)
        val customCards = runCatching { CardStorageReader(ForgeConstants.USER_CUSTOM_CARDS_DIR, null, false) }.getOrNull()
        val customTokens = runCatching { CardStorageReader(ForgeConstants.USER_CUSTOM_TOKENS_DIR, null, false) }.getOrNull()
        CardTranslation.preloadTranslation(ForgeCatalog.LANGUAGE, ForgeConstants.LANG_DIR)

        val db =
            StaticData(
                cards,
                tokens,
                customCards,
                customTokens,
                ForgeConstants.EDITIONS_DIR,
                ForgeConstants.USER_CUSTOM_EDITIONS_DIR,
                ForgeConstants.BLOCK_DATA_DIR,
                ForgeConstants.SETLOOKUP_DIR,
                CardDb.CardArtPreference.LATEST_ART_ALL_EDITIONS.name,
                true, // load unknown cards
                true, // load non-legal cards
                false, // custom cards in deck conformance
                true, // smart card art
                null, // preferred-language printings: off for English
                null, // no excluded sets
            )
        val formats =
            GameFormat.Collection(
                GameFormat.Reader(File(ForgeConstants.FORMATS_DATA_DIR), File(ForgeConstants.USER_FORMATS_DIR), false),
            )
        db.setStandardPredicate(formats.standard.filterRules)
        db.setPioneerPredicate(formats.pioneer.filterRules)
        db.setModernPredicate(formats.modern.filterRules)
        db.setCommanderPredicate(formats.get("Commander").filterRules)
        db.setOathbreakerPredicate(formats.get("Oathbreaker").filterRules)
        db.setBrawlPredicate(formats.get("Brawl").filterRules)
        db.setFilteredHandsEnabled(false)
        db.setMulliganRule(MulliganDefs.getDefaultRule())
        Spell.setPerformanceMode(false)

        AiProfileUtil.loadAllProfiles(ForgeConstants.AI_PROFILE_DIR)
        AiCardLists.configure(
            { FileUtil.readFile(ForgeConstants.AI_CARD_ROLES_FILE) },
            { FileUtil.readFile(ForgeConstants.COMMANDER_BRACKET_COMBOS_FILE) },
            { FileUtil.readFile(ForgeConstants.AI_COMMANDER_COMBOS_FILE) },
        )
        ComboCatalog.configure { FileUtil.readFile(ForgeConstants.AI_COMBOS_FILE) }
        // Forge's default keeps the AI's Flat Monte Carlo cards in AI-built decks.
        CardAiHints.setKeptForFlatMc(AiCardLists::isFlatMcPlayable)
        AiProfileUtil.setAiSideboardingMode(AiProfileUtil.AISideboardingMode.AI)
        return formats
    }

    private fun loadTypesAndKeywords() {
        if (!CardType.Constant.LOADED.isSet) {
            val sections = FileSection.parseSections(FileUtil.readFile(ForgeConstants.TYPE_LIST_FILE))
            for ((section, lines) in sections) CardType.Helper.parseTypes(section, lines)
            CardType.Constant.LOADED.set()
        }
        val keywords = FileUtil.readFile(ForgeConstants.KEYWORD_LIST_FILE)
        if (keywords.size > 1) keywords.filter { it.length > 1 }.forEach(CardUtil.NON_STACKING_LIST::add)
    }
}

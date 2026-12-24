package leyline.bridge.bootstrap

import forge.card.CardDb
import forge.localinstance.properties.ForgePreferences.FPref
import forge.model.FModel

/**
 * Loads [ForgeCatalog] through Forge's desktop model (`FModel`): preferences,
 * desktop data and the card database. JVM composition roots and test support
 * call it; the match runtime never does, so an embedding host can load the
 * catalog with [CoreCatalog] instead and keep `FModel` out of reach.
 */
object GameBootstrap {
    /**
     * Loads the JVM-wide catalog through `FModel`. The first load selects the
     * resource catalog and eager/lazy loading policy; later calls wait for it
     * and reuse it. A host requiring lazy loading must opt in before another
     * caller loads the catalog.
     */
    fun initializeCardDatabase(
        quiet: Boolean = false,
        lazyCards: Boolean = false,
    ) {
        if (quiet) CardDb.quietInit = true
        ForgeCatalog.load {
            ForgeCatalog.ensureGuiBase()
            FModel.initialize(null) { preferences ->
                preferences.setPref(FPref.LOAD_CARD_SCRIPTS_LAZILY, lazyCards)
                preferences.setPref(FPref.UI_LANGUAGE, ForgeCatalog.LANGUAGE)
                preferences.setPref(FPref.DECKGEN_CARDBASED, false)
                // Leyline's games do not run this search, so AI-built decks leave out the cards only it can play.
                preferences.setPref(FPref.MATCH_AI_FLAT_MONTE_CARLO, false)
                null
            }
            FModel.getFormats()
        }
    }

    /**
     * Lets the first catalog reader load the catalog through [initializeCardDatabase]
     * when no load has started. Installs the loader only; loads nothing itself.
     */
    fun loadCardDatabaseOnDemand(quiet: Boolean = false) {
        ForgeCatalog.loadOnDemand { initializeCardDatabase(quiet) }
    }
}

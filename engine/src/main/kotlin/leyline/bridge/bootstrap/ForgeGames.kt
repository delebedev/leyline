package leyline.bridge.bootstrap

import forge.ai.LobbyPlayerAi
import forge.deck.Deck
import forge.game.Game
import forge.game.GameRules
import forge.game.GameStage
import forge.game.GameType
import forge.game.Match
import forge.game.phase.PhaseType
import forge.game.player.Player
import forge.game.player.RegisteredPlayer
import forge.gui.GuiBase
import forge.gui.interfaces.IGuiGame
import forge.player.LobbyPlayerHuman
import forge.player.PlayerControllerHuman
import leyline.bridge.types.SeatId
import leyline.bridge.forge.PlayerController as BridgedPlayerController

/** True when game rules indicate a puzzle (either primary type or applied variant). */
val Game.isPuzzle: Boolean
    get() = rules.gameType == GameType.Puzzle || rules.hasAppliedVariant(GameType.Puzzle)

/** True when game rules indicate Commander. */
val Game.isCommander: Boolean
    get() = COMMANDER_GAME_TYPES.any { rules.gameType == it || rules.hasAppliedVariant(it) }

private val COMMANDER_GAME_TYPES = setOf(GameType.Commander, GameType.Brawl, GameType.Oathbreaker)

/** Commander-family game type slugs (used for deck validation, game creation). */
val COMMANDER_VARIANTS = setOf("commander", "brawl", "oathbreaker")

/** Arena Brawl starting life (vs 40 for Commander/EDH, 20 for Standard). */
const val BRAWL_STARTING_LIFE = 25

fun isCommanderVariant(gameType: String): Boolean = gameType.lowercase() in COMMANDER_VARIANTS

/**
 * Builds Forge [Game]s for the match runtime. Card lookups read the catalog a host
 * loaded through [ForgeCatalog]; nothing here starts a catalog load.
 */
object ForgeGames {
    private fun humanLobbyPlayer(name: String = "Human") =
        object : LobbyPlayerHuman(name) {
            // Forge's default swaps "Human" for the desktop player-name preference, which is empty
            // here. An empty name breaks keywords built from it, such as protection from a chosen player.
            override fun createIngamePlayer(
                game: Game,
                id: Int,
            ): Player =
                Player(name, game, id).also { player ->
                    player.setFirstController(PlayerControllerHuman(game, player, this))
                }

            override fun createMindSlaveController(
                master: Player,
                slave: Player,
            ): forge.game.player.PlayerController =
                (master.controller as? BridgedPlayerController)?.forControlledPlayer(slave)
                    ?: super.createMindSlaveController(master, slave)
        }

    fun createGame(): Game {
        ForgeCatalog.initializeLocalization()
        ForgeCatalog.ensureGuiBase()

        val players = mutableListOf<RegisteredPlayer>()
        val deck = Deck()

        // Human + AI so startGameLoop creates bridges for the human seat.
        players.add(RegisteredPlayer(deck).setPlayer(humanLobbyPlayer("player1")))
        players.add(RegisteredPlayer(deck).setPlayer(LobbyPlayerAi("player2", null)))

        val rules = GameRules(GameType.Constructed)
        val match = Match(rules, players, "Forge Web")
        val game = Game(players, rules, match)

        // Attach headless GUI so PCHuman callbacks don't NPE
        val humanController = game.players.firstOrNull()?.controller
        if (humanController is PlayerControllerHuman && humanController.gui == null) {
            humanController.gui = headlessGuiGame()
        }

        val activePlayer = game.players.first()
        game.age = GameStage.Play
        game.phaseHandler.devModeSet(PhaseType.MAIN1, activePlayer)
        game.phaseHandler.onStackResolved()

        game.updateTurnForView()
        game.updatePhaseForView()
        game.updatePlayerTurnForView()

        return game
    }

    /** Lightweight placeholder for lobby rooms — two AI players, no GUI init. */
    fun createLobbyPlaceholder(): Game {
        ForgeCatalog.initializeLocalization()
        val deck = Deck()
        val players = mutableListOf<RegisteredPlayer>()
        players.add(RegisteredPlayer(deck).setPlayer(LobbyPlayerAi("p1", null)))
        players.add(RegisteredPlayer(deck).setPlayer(LobbyPlayerAi("p2", null)))
        val rules = GameRules(GameType.Constructed)
        val match = Match(rules, players, "Lobby")
        return Game(players, rules, match)
    }

    fun createPuzzleGame(controlledSeat: SeatId = SeatId(1)): Game {
        ForgeCatalog.initializeLocalization()
        require(controlledSeat.value in 1..2) { "Puzzle controlled seat must be 1 or 2" }
        val players = mutableListOf<RegisteredPlayer>()
        val deck = Deck()

        val human =
            RegisteredPlayer(deck)
                .setPlayer(humanLobbyPlayer())
        human.startingHand = 0

        val ai =
            RegisteredPlayer(deck)
                .setPlayer(LobbyPlayerAi("AI", null))
        ai.startingHand = 0

        if (controlledSeat.value == 1) {
            players.add(human)
            players.add(ai)
        } else {
            players.add(ai)
            players.add(human)
        }

        val rules = GameRules(GameType.Puzzle)
        val match = Match(rules, players, "Forge Web")
        val game = Game(players, rules, match)

        // Puzzle setup relies on a GUI-tagged human controller. In headless mode,
        // attach a no-op GUI so controller callbacks (mana pool/current player) don't crash.
        val humanController = game.players.firstOrNull { it.lobbyPlayer !is LobbyPlayerAi }?.controller
        if (humanController is PlayerControllerHuman && humanController.gui == null) {
            humanController.gui = headlessGuiGame()
        }

        return game
    }

    fun createHumanVsHumanGame(
        deck1: Deck,
        deck2: Deck,
        variant: String?,
    ): Game {
        ForgeCatalog.initializeLocalization()
        val gameType = variant?.takeIf(::isCommanderVariant)?.let(::resolveCommanderVariant) ?: GameType.Constructed
        val rules = GameRules(gameType)
        if (gameType != GameType.Constructed) rules.addAppliedVariant(gameType)
        if (gameType == GameType.Commander) rules.setFreeFirstMulligan(true)
        val players =
            listOf(deck1, deck2).mapIndexed { index, deck ->
                val registration = if (gameType == GameType.Constructed) RegisteredPlayer(deck) else RegisteredPlayer.forCommander(deck)
                if (gameType == GameType.Brawl) registration.startingLife = BRAWL_STARTING_LIFE
                registration.setPlayer(humanLobbyPlayer("Player ${index + 1}"))
            }
        val game = Game(players, rules, Match(rules, players, "Forge Web"))
        game.players.forEach { (it.controller as PlayerControllerHuman).gui = headlessGuiGame() }
        return game
    }

    /**
     * Create a constructed game (human vs AI) with decks on [RegisteredPlayer].
     *
     * Zones are populated by the engine via [Match.startGame] when
     * [leyline.bridge.coord.GameLoopController.start] is called.
     */
    fun createConstructedGame(
        humanDeck: Deck,
        aiDeck: Deck,
    ): Game {
        ForgeCatalog.initializeLocalization()

        val players = mutableListOf<RegisteredPlayer>()

        val human =
            RegisteredPlayer(humanDeck)
                .setPlayer(humanLobbyPlayer())
        players.add(human)

        val ai =
            RegisteredPlayer(aiDeck)
                .setPlayer(LobbyPlayerAi("AI", null))
        players.add(ai)

        val rules = GameRules(GameType.Constructed)
        val match = Match(rules, players, "Forge Web")
        val game = Game(players, rules, match)

        // Attach headless GUI to human controller (same as puzzle flow)
        val humanController = game.players.firstOrNull()?.controller
        if (humanController is PlayerControllerHuman && humanController.gui == null) {
            humanController.gui = headlessGuiGame()
        }

        return game
    }

    fun createCommanderGame(
        humanDeck: Deck,
        aiDeck: Deck,
        variant: String = "commander",
    ): Game {
        ForgeCatalog.initializeLocalization()

        val gameType = resolveCommanderVariant(variant)
        val isBrawl = gameType == GameType.Brawl
        val players = mutableListOf<RegisteredPlayer>()

        val human =
            RegisteredPlayer
                .forCommander(humanDeck)
                .setPlayer(humanLobbyPlayer())
        if (isBrawl) human.startingLife = BRAWL_STARTING_LIFE
        players.add(human)

        val ai =
            RegisteredPlayer
                .forCommander(aiDeck)
                .setPlayer(LobbyPlayerAi("AI", null))
        if (isBrawl) ai.startingLife = BRAWL_STARTING_LIFE
        players.add(ai)

        val rules = GameRules(gameType)
        rules.addAppliedVariant(gameType)
        // This local Commander flow grants a free first redraw; generic two-player Commander does not.
        if (gameType == GameType.Commander) rules.setFreeFirstMulligan(true)
        val match = Match(rules, players, "Forge Web")
        val game = Game(players, rules, match)

        // Attach headless GUI to human controller
        val humanController = game.players.firstOrNull()?.controller
        if (humanController is PlayerControllerHuman && humanController.gui == null) {
            humanController.gui = headlessGuiGame()
        }

        return game
    }

    /**
     * Create a constructed game between two AI players (mirror mode).
     * No human controller, no headless GUI — both seats get the engine's
     * default [forge.ai.PlayerControllerAi].
     */
    fun createAiVsAiGame(
        deck1: Deck,
        deck2: Deck,
    ): Game {
        ForgeCatalog.initializeLocalization()

        val players = mutableListOf<RegisteredPlayer>()
        players.add(RegisteredPlayer(deck1).setPlayer(LobbyPlayerAi("AI 1", null)))
        players.add(RegisteredPlayer(deck2).setPlayer(LobbyPlayerAi("AI 2", null)))

        val rules = GameRules(GameType.Constructed)
        val match = Match(rules, players, "Forge Web")
        return Game(players, rules, match)
    }

    /**
     * Create a commander-variant game between two AI players (mirror mode).
     * Same as [createAiVsAiGame] but with Commander/Brawl/Oathbreaker rules.
     */
    fun createAiVsAiCommanderGame(
        deck1: Deck,
        deck2: Deck,
        variant: String = "commander",
    ): Game {
        ForgeCatalog.initializeLocalization()

        val gameType = resolveCommanderVariant(variant)
        val isBrawl = gameType == GameType.Brawl
        val players = mutableListOf<RegisteredPlayer>()
        val p1 = RegisteredPlayer.forCommander(deck1).setPlayer(LobbyPlayerAi("AI 1", null))
        val p2 = RegisteredPlayer.forCommander(deck2).setPlayer(LobbyPlayerAi("AI 2", null))
        if (isBrawl) {
            p1.startingLife = BRAWL_STARTING_LIFE
            p2.startingLife = BRAWL_STARTING_LIFE
        }
        players.add(p1)
        players.add(p2)

        val rules = GameRules(gameType)
        rules.addAppliedVariant(gameType)
        if (gameType == GameType.Commander) rules.setFreeFirstMulligan(true)
        val match = Match(rules, players, "Forge Web")
        return Game(players, rules, match)
    }

    /**
     * Finalize a pre-initialized game (puzzle/sandbox) for the game loop.
     * Sets age to Play and preserves the phase/player/turn set by
     * [Puzzle.applyGameOnThread] (via `ActivePhase` in the .pzl file).
     * Only defaults to MAIN1 if the puzzle didn't specify a phase.
     *
     * NOT used for constructed/commander — those go through
     * [Match.startGame] via [leyline.bridge.coord.GameLoopController.start].
     */
    fun finalizeForPuzzle(game: Game) {
        game.age = GameStage.Play

        // Puzzle.applyGameOnThread calls devModeSet with ActivePhase.
        // Only default to MAIN1 if the puzzle didn't specify a phase.
        if (game.phaseHandler.phase == null) {
            val activePlayer = game.players.first()
            game.phaseHandler.devModeSet(PhaseType.MAIN1, activePlayer, false, 1)
        }

        game.updateTurnForView()
        game.updatePhaseForView()
        game.updatePlayerTurnForView()
    }

    private fun headlessGuiGame(): IGuiGame {
        ForgeCatalog.ensureGuiBase()
        return GuiBase.getInterface().getNewGuiGame()
    }

    /** Map a lowercase variant string to the engine [GameType]. */
    private fun resolveCommanderVariant(variant: String): GameType =
        when (variant.lowercase()) {
            "commander" -> GameType.Commander
            "brawl" -> GameType.Brawl
            "oathbreaker" -> GameType.Oathbreaker
            else -> GameType.Commander
        }
}

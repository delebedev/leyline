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
import leyline.config.ARCHENEMY_COMMANDER
import leyline.config.TEAM_COMMANDER
import leyline.bridge.forge.PlayerController as BridgedPlayerController

/** True when game rules indicate a puzzle (either primary type or applied variant). */
val Game.isPuzzle: Boolean
    get() = rules.gameType == GameType.Puzzle || rules.hasAppliedVariant(GameType.Puzzle)

/** True when game rules indicate Commander. */
val Game.isCommander: Boolean
    get() = COMMANDER_GAME_TYPES.any { rules.gameType == it || rules.hasAppliedVariant(it) }

private val COMMANDER_GAME_TYPES = setOf(GameType.Commander, GameType.Brawl, GameType.Oathbreaker)

/** Commander-family game type slugs (used for deck validation, game creation). */
val COMMANDER_VARIANTS = setOf("commander", TEAM_COMMANDER, ARCHENEMY_COMMANDER, "brawl", "oathbreaker")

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

    fun createPuzzleGame(
        controlledSeat: SeatId = SeatId(1),
        playerCount: Int = 2,
    ): Game {
        ForgeCatalog.initializeLocalization()
        require(controlledSeat.value in 1..playerCount)
        val players =
            (1..playerCount).map { seat ->
                val player =
                    if (seat ==
                        controlledSeat.value
                    ) {
                        humanLobbyPlayer()
                    } else {
                        LobbyPlayerAi(if (playerCount == 2) "AI" else "AI $seat", null)
                    }
                RegisteredPlayer(Deck()).setPlayer(player).also { it.startingHand = 0 }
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

    /**
     * Creates a deck game with one player per deck in seat order; the seats in [people] get a human
     * controller, the rest Forge's AI. Draft and Commander-family variants apply their own game type.
     *
     * Zones are populated by the engine via [Match.startGame] when
     * [leyline.bridge.coord.GameLoopController.start] is called.
     */
    fun createDeckGame(
        decks: List<Deck>,
        variant: String? = null,
        people: Set<SeatId> = setOf(SeatId(1)),
    ): Game {
        ForgeCatalog.initializeLocalization()
        val commanderType = variant?.takeIf(::isCommanderVariant)?.let(::resolveCommanderVariant)
        val gameType = commanderType ?: if (variant == "draft") GameType.Draft else GameType.Constructed
        val commander = commanderType != null
        val rules = GameRules(gameType)
        if (commander) rules.addAppliedVariant(gameType)
        val teamVariant = resolveTeamVariant(variant)
        val archenemy = teamVariant == GameType.Archenemy
        if (teamVariant != null) {
            require(decks.size == 4) { "${teamVariant.name} needs four decks" }
            rules.addAppliedVariant(teamVariant)
        }
        val bossSeat = SeatId(4)
        if (archenemy) {
            require(SeatId(1) in people && people.all { it.value in 1..3 }) {
                "Archenemy Commander needs at least one human hero and an AI boss"
            }
        }
        val schemes = if (archenemy) PreviewSchemes.deck() else null
        // This local Commander flow grants a free first redraw; generic two-player Commander does not.
        if (gameType == GameType.Commander) rules.setFreeFirstMulligan(true)
        var aiCount = 0
        val players =
            decks.mapIndexed { index, deck ->
                val seat = SeatId(index + 1)
                val boss = archenemy && seat == bossSeat
                val registration =
                    when {
                        teamVariant != null ->
                            RegisteredPlayer
                                .forVariants(
                                    decks.size,
                                    setOf(GameType.Commander, teamVariant),
                                    deck,
                                    schemes.takeIf { boss },
                                    boss,
                                    null,
                                    null,
                                ).apply {
                                    teamNumber =
                                        if (teamVariant == GameType.TwoHeadedGiant) {
                                            index / 2 + 1
                                        } else if (boss) {
                                            2
                                        } else {
                                            1
                                        }
                                }
                        commander -> RegisteredPlayer.forCommander(deck)
                        else -> RegisteredPlayer(deck)
                    }
                if (gameType == GameType.Brawl) registration.startingLife = BRAWL_STARTING_LIFE
                registration.setPlayer(
                    when {
                        seat in people -> if (people.size == 1) humanLobbyPlayer() else humanLobbyPlayer("Player ${seat.value}")
                        boss -> LobbyPlayerAi("Archenemy", null)
                        decks.size == 2 && people.isNotEmpty() -> LobbyPlayerAi("AI", null)
                        else -> LobbyPlayerAi("AI ${++aiCount}", null)
                    },
                )
            }
        val game = Game(players, rules, Match(rules, players, "Forge Web"))
        game.players.forEach { (it.controller as? PlayerControllerHuman)?.gui = headlessGuiGame() }
        return game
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

    private fun resolveTeamVariant(variant: String?): GameType? =
        when (variant?.lowercase()) {
            TEAM_COMMANDER -> GameType.TwoHeadedGiant
            ARCHENEMY_COMMANDER -> GameType.Archenemy
            else -> null
        }

    /** Map a lowercase variant string to the engine [GameType]. */
    private fun resolveCommanderVariant(variant: String): GameType =
        when (variant.lowercase()) {
            "commander", TEAM_COMMANDER, ARCHENEMY_COMMANDER -> GameType.Commander
            "brawl" -> GameType.Brawl
            "oathbreaker" -> GameType.Oathbreaker
            else -> GameType.Commander
        }
}

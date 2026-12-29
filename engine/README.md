# Runs a game of Magic

This starts a match, asks each player for their decisions, and turns what happens into the messages a client shows.

It doesn't decide what is legal or how the computer plays: the [Forge](https://github.com/Card-Forge/forge) rules engine does. Network connections and the lobby are in [native](../native/README.md).

**Start here:** [InProcessMatchRuntime.kt](src/main/kotlin/leyline/match/InProcessMatchRuntime.kt) is how another program embeds a match. [Architecture](../docs/architecture.md) follows one decision through the engine. Before changing anything, read the [engine rules](AGENTS.md).

- `bridge` talks to Forge: [its guide](src/main/kotlin/leyline/bridge/README.md).
- `game` turns the state of the game into messages: [its guide](src/main/kotlin/leyline/game/README.md).
- `match` receives a player's messages and passes each answer on. The lobby's side of starting one is [matchmaking](../domain/src/main/kotlin/leyline/domain/service/MatchmakingService.kt).
- `copilot` proposes an answer to the open question, taken from Forge's computer player: [its rules](src/main/kotlin/leyline/copilot/AGENTS.md).
- `src/harness` plays whole games without a client, for tests and tools. It is not part of the engine jar.

# The server you start

This puts the other modules together into the local Leyline server and starts it.

It holds no game or lobby logic: see [engine](../engine/README.md) and [native](../native/README.md). A program that embeds the engine doesn't need this folder. There is no build file here, because the [root build](../build.gradle.kts) compiles it.

**Start here:** [LeylineMain.kt](main/kotlin/leyline/LeylineMain.kt) is what `just serve` runs. [LeylineServer.kt](main/kotlin/leyline/infra/LeylineServer.kt) connects the parts. To play on it, follow the [local setup](../docs/local-client-setup.md).

- `config` reads the settings from `leyline.toml` and the environment.
- `infra` runs the servers. Its `persistence` saves players, decks and drafts.
- `debug` lets local tools load a puzzle or ask for a play while a game runs: [endpoints](../docs/copilot-endpoints.md).
- `cli` holds one-time commands, such as filling a new player database with decks.

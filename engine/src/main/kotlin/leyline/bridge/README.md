# Between Leyline and Forge

This is where Leyline runs the Forge rules engine, and where Forge waits for a player's decision.

It doesn't build the messages for the client: that is [game](../game/README.md). It doesn't work out rules either. Forge gives the answer and this passes it on: see [Forge concepts](../../../../../../docs/forge-api-concepts.md).

**Start here:** [PlayerController.kt](forge/PlayerController.kt) is what Forge calls when a player must choose. Forge runs on its own thread, so read [Bridge threading](../../../../../../docs/bridge-threading.md) before changing how it waits.

- `bootstrap` loads Forge's cards and creates games.
- `forge` replaces the parts of Forge that would ask a person at a screen: [its rules](forge/AGENTS.md).
- `interaction` picks the kind of question that fits Forge's request.
- `handoff` holds the questions and answers that pass between Forge's thread and the player's.
- `coord` runs the game thread, opens each question and publishes the messages in order.
- `types` holds the small values the rest of the engine shares, such as card and seat numbers.

# Decks, puzzles and lists the checks read

These are the text files that the server, the tests and the automatic checks load.

There is no card database here: card names and identifiers come through [CardRepository](../engine/src/main/kotlin/leyline/game/data/CardRepository.kt). Lobby events and formats are in [domain](../domain/README.md), and expected messages in [conformance](../conformance/README.md).

**Start here:** [puzzles](puzzles/README.md) holds saved boards, each set up to test one thing. Its `sets` are the scripts that play them. The [puzzle guide](../docs/puzzle-harness.md) explains how to write one.

- `decks` fills a new player database. Simulated games play the same decks.
- `simclient` configures the [simulated games](../docs/simclient-iteration.md) and lists the faults they may still show.
- `offer-diff-pool` lists the cards whose offered plays are compared with Forge's own, and the differences accepted so far.
- `spectator-rotation.txt` names the decks the public spectator feed takes turns with.

In every `known-` list a line is an open fault or an accepted difference. The top of each file says when a line may be added and when it must go.

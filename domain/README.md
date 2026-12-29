# Players, decks, events and drafts

This holds what Leyline knows about a player outside a game: their decks, the events they joined, their drafts and results.

It is not the rules of Magic: a game runs in [engine](../engine/README.md). It doesn't talk to a client or a database either. [native](../native/README.md) sends these values to the client, and [app](../app/README.md) saves them.

**Start here:** [CourseService.kt](src/main/kotlin/leyline/domain/service/CourseService.kt) follows a player through an event; a course is one player's run in it. [MatchCoordinator.kt](src/main/kotlin/leyline/domain/service/MatchCoordinator.kt) carries the chosen deck and event from the lobby into the game.

- `repo` says what must be saved and loaded, without saying how.
- `service` holds the logic. `DraftService` runs a draft, and the engine supplies the packs.
- `src/main/resources/fd-bootstrap` lists the events, queues and formats the lobby offers. Before adding a draft set, read the [set rules](AGENTS.md).

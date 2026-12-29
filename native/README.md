# Connections for the desktop client

This signs the client in, answers its lobby requests and carries its messages to and from a game.

It doesn't run the game: [engine](../engine/README.md) does. Decks, events and drafts are in [domain](../domain/README.md), and [app](../app/README.md) starts it all.

**Start here:** [FrontDoorHandler.kt](src/main/kotlin/leyline/native/frontdoor/FrontDoorHandler.kt) answers the lobby. [NativeMatchDoorBootstrap.kt](src/main/kotlin/leyline/native/matchdoor/NativeMatchDoorBootstrap.kt) opens the connection for games.

- `account` handles sign-in over HTTP.
- `frontdoor` is the lobby connection. Its `wire` reads requests and builds answers. `LobbyStubs` answers what Leyline doesn't support.
- `matchdoor` is the game connection. It passes messages to the engine and keeps their order.
- `protocol` splits the byte stream into messages for both connections.

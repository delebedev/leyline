# From the state of the game to messages

This reads the running Forge game and builds the messages that describe it to a client.

It doesn't decide what happens in the game: Forge does, through [bridge](../bridge/README.md). Sending the messages and receiving answers is in [match](../match/MatchSession.kt). What a message must say is in the [protocol reference](../../../../../../docs/protocol/README.md).

**Start here:** [BundleBuilder.kt](bundle/BundleBuilder.kt) builds the messages for each moment of a game. [StateMapper.kt](mapping/StateMapper.kt) describes the board.

- `snapshot` copies the game once, so that the board shows one fixed moment. `event` keeps what happened, in order.
- `mapping` turns that copy into the board. For the allowed plays it also asks the running game what is legal and what it costs, so that step belongs on Forge's thread. `annotations` says what changed and why.
- `bundle` puts a complete group of messages together, including the questions.
- `state` remembers what the client was told. `GameBridge` there also creates and starts the game.
- `data` looks up cards. `codes` holds the protocol's fixed names and numbers.
- `generator` loads puzzles and makes booster packs, before a game starts.

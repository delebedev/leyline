# What the messages of a game must contain

Each file in `contracts` names one scripted test game and states which messages it must produce, with which values and in which order.

This is not a description of the protocol: that is the [protocol reference](../docs/protocol/README.md). The code that checks the files is [ProtocolContract.kt](../engine/src/testSupport/kotlin/leyline/testkit/ProtocolContract.kt).

**Start here:** [combat-attack-main2.yaml](contracts/combat-attack-main2.yaml) is an ordinary attack. [Protocol conformance](../docs/protocol-conformance.md) explains the format and how to run the checks.

- The scripts of the games are in [data/puzzles/sets](../data/puzzles/sets), and the boards they start from are beside them.
- Several contracts can check the same game.

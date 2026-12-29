# engine

Forge bridge and GRE match-session engine. Native TCP and external in-process hosts feed parsed GRE messages into the transport-neutral runtime; ports and byte framing live outside this module.

- **Forge coupling is structural:** `PlayerController` extends `PlayerControllerHuman`; `ForgeGames` constructs Forge `Match`, `Game`, and `Deck`.
- **Forge is the engine:** engine translates Forge's answers; new code adds no parallel math (payment plans, affordability, cost and rules checks). When Leyline and Forge disagree, read Forge's answer and fix Forge's bug in `forge/`. See `docs/forge-api-concepts.md` §1.
- **Before changing `forge/`, find whose fault it is.** Use Forge the way its desktop client does. If that works on the same board, Leyline is breaking Forge's contract and the fix belongs here. `docs/forge-api-concepts.md` §1 has the steps, `forge/AGENTS.md` the fork's own rules.
- **Third fix, stop and look.** When a mechanism needs a third fix for the same wrong assumption, ask first whether it can be deleted.
- **Proto pervasive:** GRE protobuf is the output format, not an anti-corruption boundary.

## Packages

```
bridge/      Forge adapter and engine-thread interaction surface.
config/      EngineSettings and runtime match config.
copilot/     Proposed answers to the open prompt, from Forge's AI.
game/        Engine state -> GRE protobuf mapping, annotations, data, generators.
infra/       Message sinks and output plumbing.
match/       MatchConnection, MatchSession, FamiliarSession, combat/targeting/mulligan/puzzle handlers.
protocol/    GRE handshake helpers. TCP frame codecs live in native.protocol.
```

`leyline.tooling` (headless match harness, simclient, and neutral synthetic artifacts) lives in the separate `harness`
source set (`src/harness/kotlin/`, not `src/main/`) so none of it ships in the engine
jar. It compiles against main's classes and is on the classpath for engine tests and
the `simclient` JavaExec task.

Proof ownership is explicit: `MatchFlowHarness` executes deterministic acceptance
YAML; simclient discovers and reproduces synthetic Playthrough failures; the live
client runs the same scripted intent through the Arena head; Copilot/Pilot owns
autonomous robustness; conformance compares protocol fidelity. Forge AI is an
upstream rules-engine solver or autonomous advisor, not the acceptance executor.

ArchUnit enforces internal layering. Keep transport identity out of engine: engine advances a match from parsed GRE messages while protocol hosts own framing and connection policy. Concrete rules live in `PackageLayeringTest` (`engine/src/test/kotlin/leyline/architecture/`); match-handler constructor contracts are enforced alongside it in `HandlerConstructorContractTest`.

Read `docs/forge-api-concepts.md` before changing Forge-facing code.

Zone transfers are event-first. Preserve ordered `ZoneMove` facts and immutable
Forge cause identity through `FrameEventLog`; use `ZoneMoveLedger` for transfer
category and affector source. Final snapshots describe projected state, not
intermediate moves. `TransferCategoryResolver` is fallback-only for missing or
synthetic event context, and every such fallback must remain observable.

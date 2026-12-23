# simclient

Synthetic GRE-log generator. Drives a Leyline match in-process through `MatchSession`, `GameBridge`, and Forge; writes Player.log-shaped output plus metadata and stats under `engine/build/simclient/`.

Use `docs/simclient-iteration.md` for the fixed-seed debugging loop, failure taxonomy, deck-vs-puzzle choice, quarantine, resume, and sharding. Treat CLI help and current code as option authority.

## Fast routes

```bash
just test-simclient                              # full simclient test lane
just simclient                                   # default matrix + scry ingest
just simclient --decks mono-r-burn --seeds 1..10   # focused deck/seed range
SIMCLIENT_POLICY=forge-ai just simclient --decks bears --seeds 3  # policy + fixed seed
just simclient --puzzles bolt-face.pzl --seeds 7   # puzzle matrix
```

Deck and puzzle rows use the native client card database by default, resolved
through `leyline.game.data.ClientCardDatabase` (`LEYLINE_CARD_DB` override or
standard-location autodiscovery). Use `--card-catalog forge` for Forge Web and
Forge-only deck workloads. Store reusable decks under `data/decks/` and
reference them by basename. Use environment variables or CLI flags for run
configuration; do not hardcode local paths.

## Ownership

- `SimClientDriver` — game loop and orchestration.
- `SimPromptLedger` — active/handled/retired prompt lifecycle and stall fingerprints.
- `SimPromptPolicy` — retry-aware policy fallback, telemetry, and submission routing.
- `PromptDecisionAdvisor` — shared prompt-family decision authority in the main source set.
- `SimDecisionEncoder` — the one encoding of a `SimDecision`, shared with Copilot, in the main source set.
- `SimDecisionSubmitter` — paces the encoded messages through the harness; builds none itself.
- `ActionAttemptLedger` — per-turn action attempts and outcomes.
- `leyline.tooling.artifact.SyntheticArtifactRun` — shared GRE log framing,
  canonical enum conversion, metadata sidecars, quarantine details, and optional
  paired-artifact ingestion. `SyntheticArtifactWriter` is the lower-level log
  stream used by that run and by focused writer tests.
- `PeopleGame` — a table with several people: one player per seat, `PersonView` for what that
  seat received and its checks, `PeopleTableRuntime` as the only user of the match runtime's API.
- `GameLogCollector` — per-row warning/error telemetry.
- `leyline.tooling.headless.MatchFlowHarness` — generic in-process session wiring shared with tests.
- This harness package — CLI/config, matrix expansion, watchdog, policy telemetry,
  stats, and summary. Artifact lifecycle belongs to the neutral artifact package.

Keep policy, telemetry, and row orchestration here. Put generic session response helpers in the headless harness. Policies return decisions; they do not submit directly.

Simclient owns synthetic Playthrough discovery, fixed-seed reproduction,
policy-realization probes, and synthetic game output. It is not the
deterministic acceptance executor, a live-client driver, or a conformance
comparison engine.

## Policy priorities

Improve policy for coverage and valid progress, not abstract playing strength:

1. eliminate stale/no-pending submissions and prompt loops;
2. answer prompt families that terminate runs;
3. unlock more turns, cards, and mechanics;
4. optimize combat/strategy only when it dominates failures.

A dumb legal response beats a clever unstable one. Repeated fingerprints indicate one policy/ledger defect, not many card bugs.

## Forge-AI load-bearing rules

1. Keep Leyline's bridged `PlayerController` registered. Forge AI is an advisor, never the player's installed controller.
2. Wrap every advisor call in `Player.runWithController(..., aiController)`; Forge AI internals assume an AI controller during the call.
3. Skip advisor work on pass-only action requests; latency can outlive the active priority window and create stale submissions.
4. Keep greedy fallback when the advisor has no mapped or useful answer.

Add a prompt-family route to `PromptDecisionAdvisor`, not the driver. Return a
complete `SimDecision` or a typed unavailable reason. Keep retry suppression,
strategic fallback, telemetry, and submission in this package. Copilot uses the
same desired decision and the same encoded messages, but delivers them step by step.

## Prompt responder changes

When a prompt stalls:

1. Add or extend the shared advisor decision for that GRE type.
2. Encode a new decision in `SimDecisionEncoder`. Change `MatchFlowHarness` only when its delivery needs its own waits; the `respondTo*` helpers are for scripted tests.
3. Ensure `SyntheticArtifactWriter` preserves the canonical message shape when the type is emitted.
4. Ensure prompt detection/ledger retirement includes the type.
5. Test one successful response and one retirement/stale-prompt case.

Do not add a driver branch that bypasses the ledger or submits directly.

## Verification

For simclient tooling changes:

1. run the focused unit tests;
2. run `just test-simclient`;
3. run one representative fixed seed through `just simclient`;
4. inspect stats and generated log/metadata shape;
5. run `just test-acceptance` when the deterministic YAML path is affected;
6. run a small widened range when policy or orchestration changed.

The broad matrix is discovery evidence. Focused tests and deterministic acceptance remain the regression contract.

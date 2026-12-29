# engine tests

Operational guidance for tests under `engine/src/test/kotlin/leyline/`. Read
`engine/AGENTS.md` for production architecture and Forge boundaries.

## Choose the cheapest lane that proves the behavior

| Lane | Base/tag | Use when |
|---|---|---|
| Unit | bare `FunSpec` + `UnitTag` | Pure values and deterministic policy; no game or harness |
| Board | `BoardTest` (`BoardTag`) | Direct bridge, mapper, annotation, action, or snapshot behavior |
| Integration | `SessionTest` (`IntegrationTag`) | A real `MatchSession` must drive priority, prompts, combat, or resolution |
| Simclient | bare `FunSpec` + `SimClientTag` in `engine/src/simClientTest/` | Simclient runtime behavior |

`BoardTest` supports several setup depths. Prefer `startWithBoard`; use
`startPuzzleAtMain1` for a rules-valid puzzle state and `startGameAtMain1` only
when the engine thread is part of the contract.

Use `SessionTest` only when the assertion requires game-loop interaction such
as `passUntil`, `selectTargets`, `declareAttackers`, or `respondTo*`. If a test
only inspects projected state, move it to Board. A `TierPlacementCheck`
suppression requires `@Suppress("TierPlacementCheck")` plus a comment naming
the loop behavior the rule cannot see.

A session that inspects the stack or a step between actions sets
`fullControl = true`; otherwise auto-pass carries the game on into the next
step before the assertion runs.

The harness accepts an optional prompt by itself when a cast, a land play or an
answer opened it, with or without full control; one opened by a priority pass
stays pending. To answer it in the test, call `holdNextOptionalAction()` before
the action, then `respondToOptionalAction(accept)`.

A `[state]`-only puzzle is lost at the cleanup step of turn one; raise `turns`
to play further (`docs/puzzle-harness.md`, "Turn limit and card names"). Every
cleanup step clears marked damage whatever `turns` is, so assert damage from the
`DamageDealt` annotation or read `card.damage` before cleanup.

`startWithBoard` places cards without registering their triggers. Call
`game.triggerHandler.resetActiveTriggers()` after the setup when a test expects
a trigger to fire; without it the trigger silently never goes on the stack.

A resolving trigger sits on the stack as a Forge `WrappedAbility` with its own
id. Match its prompts and stack object by that id, not by the wrapped ability's
or a sub-ability's.

A `SessionTest` session and a headless acceptance scenario fail when a prompt
hid or misfit a Forge option (`PromptOptionGap`), and report the gap before the
failure it may have caused. A session that expects a gap, such as a client enum
without a value for one of Forge's types, sets `allowPromptOptionGaps = true` and
asserts the gap; a scenario lists it under `prompt_option_gaps`.

A stream check a session or scenario is known to fail is relaxed for that
check alone, with the issue that tracks it: a session passes
`protocolFactsExcept("#<issue>: ...", check)`, a scenario lists
`"<check id> #<issue>"` (quoted, since YAML reads ` #` as a comment) under
`stream_check_gaps`.

Every direct spec declares exactly one lane tag. `BoardTest` and `SessionTest`
provide theirs automatically; semantic tags may be added separately. Do not
mix Board and Integration tests in one file.

## Place tests with their owner

- Tests with a clear production SUT mirror its package (`match`,
  `game.mapping`, `bridge.handoff`, and so on).
- `board/<domain>/` and `session/<domain>/` are for behavior-shaped tests with
  no single production owner.
- `mechanics/<keyword>/` owns mechanic action and lifecycle coverage.
- `behavior/<category>/<concept>/` owns protocol theses; `behavior/cards/`
  owns card-text behavior; `behavior/puzzles/` owns puzzle plumbing.
- `testkit/` owns test-only bases, matchers, probes, and message helpers.

A new file earns its own existence only if it holds two or more substantive
tests, needs setup no host can carry (a per-test timeout, a class-level
suppression), or has no thematic host. A single test named after a bug belongs
in the suite that should have caught it, usually as extra assertions on an
existing test rather than as a new one. Name the file for the behavior it
covers, never for the fix, the branch, or the report that prompted it.

For multi-seat sessions, cover each distinct wait and response path. Sample both
host and guest across cases; repeat a case only when the seat changes the behavior.

Architecture tests check dependencies, calls and field ownership on compiled
classes through `EngineArchitecture`. Test ordering and rollback by exercising
the runtime. Reserve source checks for facts absent from bytecode, such as
imports of inlined constants, and explain the exception.

## Use the existing harness surface

Test-only helpers live under `engine/src/test/kotlin/leyline/testkit/`;
those another lane's specs also use live under
`engine/src/testSupport/kotlin/leyline/`: `HeadlessAliases`, `MessageWalk` and
`TestExtensions` for simclient and Forge catalog, and the acceptance runner's
closure (`Board`, `BoardTest`, `SessionTest`, `ProtocolContract*`, the
`acceptance/` executor and loader) for acceptance.
Shared headless runtime code lives under
`engine/src/harness/kotlin/leyline/tooling/headless/`; tests import its aliases
from `leyline.testkit` where provided.

- Find cards and instance IDs through the probe DSL, which both `BoardTest` and
  `MatchFlowHarness` carry: `human.battlefield.card("Walking Corpse")`,
  `ai.exile.iid("Forum's Favor")`. Use `instanceIdOf` only when the zone is
  computed at runtime. Never walk `getZone(...).cards` to find a card by name —
  the DSL names the zone's contents when the lookup misses.
- Assert prompt windows through `after { ... }` and `MessageSlice` helpers.
  `expectOne*` means exactly one; use the raw message walker when repetition is
  part of the contract.
- Assert zones with `ZoneMatchers`, annotations with `annotation(type)` and the
  `detail*()` helpers, and actions with `ActionMatchers`. `beInZoneOf` and its
  wrappers mean *exactly* `count` copies and default to 1, so assert absence
  with `beMissingFrom(zone, player)` rather than negating a count.
- `aiScript` is consumed in order: a leading `DeclareNoAttackers` on the
  human's turn stays at the head, so a later `Block` never runs and the AI
  blocks on its own. Start the script with the first action the AI will take.
- Build client messages through the proto DSL. Do not duplicate inline proto
  builders or private message walkers.
- Put read-only helpers on message types. Put helpers requiring live state on
  `Board` or `MatchFlowHarness`. Spec bases own lifecycle and naming sugar, not
  behavior.

Extract a shared helper only after repeated use shows a stable contract. A
domain matcher must materially improve the failure message; otherwise prefer a
local function or direct assertion.

## Validate emitted streams

Session tests validate emitted streams by default. The sink runs every
`InvariantCheck` on every message. A check's test cites the Contract
statements the check enforces. A `// protocol:` line holds IDs only and stays
within the 140-column limit; split a long list over several lines
([citation format](../../../../../docs/protocol/README.md#citing-a-statement)).
Use `only(...)` to focus a unit test on one check, and
`protocolFactsExcept(...)` with a reason only for a tracked limitation.

For puzzle state limits and setup-action choices, read
`docs/puzzle-harness.md`.

## Reuse test cards

Card identity comes from the Forge-backed catalog by default. Naming a card is
enough: `SessionTest` and headless acceptance resolve its client grpId, ability
ids, faces, and tokens from Forge definitions, so ordinary behavioral coverage
needs no per-card YAML. The shared repository
(`TestCardRegistry.repo`) layers any retained fixture over that catalog.

Keep `engine/src/test/resources/test-cards/<card>.yaml` only when the test
asserts exact client identity the catalog cannot reproduce (a literal grpId or
ability id). Annotate a `SessionTest` spec that pins fixtures with
`@FixturePinned`. Those specs then resolve through the retained fixtures, so
never delete a fixture a pinned spec relies on. Acceptance always uses the
Forge-backed catalog and asserts semantic behavior rather than exact identity.

Use handwritten registration only when the fixture schema cannot express
required runtime ability IDs. Use `TestCardInjector.inject(...)` to place an
already registered card into a live game; it returns
`InjectedCard(card, grpId, instanceId, forgeCardId)`.

## Write assertions that fail for the claimed reason

- Assert the named outcome directly, not an indirect side effect.
- Take the expected rules result from Forge or the card's rules, never from the
  Leyline function under test.
- Prove a new check can fail: break one correct value and see that check, not
  the setup, report it.
- Use exact counts when the setup determines the count.
- Never silently return from a test when setup is missing.
- Bail-out loops must assert their terminal condition; prefer `passUntil` and
  `passThroughCombat`.
- Use `assertSoftly` for three or more related assertions.
- Do not use wall-clock correctness assertions or `Thread.sleep`; use harness
  await primitives. Timeouts may guard deadlocks but are not outcomes.
- Use named protocol constants instead of numeric literals.
- Test names are behavior sentences. Comments state current invariants, not
  history or test narration.

## Run the narrowest useful gate

- One class: `just test-one <ClassName> engine`
- Several classes: `just test-many "<ClassA> <ClassB>" engine`
- Test output: `just test-debug <ClassName> engine`
- Safe engine change: `./gradlew :engine:testGate`
- Engine-loop or concurrency change:
  `./gradlew :engine:testGate :engine:testIntegration`
- PR boundary: `just test-gate`

Use dedicated acceptance and simclient tasks when those lanes change; the
ordinary engine test task excludes them. Simclient specs live in
`engine/src/simClientTest/`, Forge catalog probes in
`engine/src/forgeCatalogTest/` and `AcceptanceSuitesTest` in
`engine/src/acceptanceTest/`, each lane compiling only its own specs; `just
test-one` does not find them. Run one with
`./gradlew :engine:testSimClient --tests <fully.qualified.Class>`,
`:engine:testForgeCatalog` or `just test-acceptance`. Kotest's project config and the tags live in
`engine/src/testSupport/`. Run engine
detekt and ktlint before push; repository hooks enforce them at pre-push.

The console prints at most three lines of a failure. The full message and
stack are in `engine/build/test-results/<task>/TEST-<fully.qualified.Class>.xml`.

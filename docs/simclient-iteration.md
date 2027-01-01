---
summary: "Fixed-seed simclient loop for turning prompt, advisor, and engine stalls into small reproducible fixes."
read_when:
  - "debugging simclient stalls, prompt loops, or advisor regressions"
  - "adding simclient telemetry or interpreting simclient stats"
  - "deciding whether to use a deck run or puzzle fixture"
  - "comparing fixed-seed runs before and after a change"
---
# Simclient Iteration Playbook

Use simclient for synthetic Playthrough discovery, fixed-seed reproduction,
policy-realization probes, and synthetic game output:

1. Reproduce with fixed decks and seeds.
2. Classify the failure from stats before reading long logs.
3. Patch one seam.
4. Rerun the exact seeds.
5. Broaden only after the original failure fingerprint collapses.

Prefer deck runs for discovery. Use puzzles after the failure class is concrete enough to make a small deterministic fixture.

## Proof ownership

Simclient is not the acceptance executor and it does not replace a scripted
YAML verdict. Route a finding through this order:

1. Simclient finds or reproduces a failure with a fixed seed.
2. A minimal `.pzl` makes the decision boundary deterministic.
3. The Forge-AI solver confirms the intended line is rules-solvable.
4. `MatchFlowHarness` proves the backend-neutral YAML contract.
5. The live client reuses that YAML intent when native delivery matters.
6. Copilot/Pilot probes autonomous robustness; conformance compares protocol
   fidelity.

Use `just simclient` as the consolidated runner entrypoint. Do not promote an
autonomous soak result directly into acceptance.

Select `--card-catalog forge` when the workload targets Forge Web or includes
Forge-only cards. Omit it for native-client work, which keeps Arena identities.

## Promotion Path

Scout rows are discovery artifacts, not acceptance contracts. Keep the original
deck, seed, and stats fingerprint intact while classifying the broad failure.
Promote a scout finding only after it compresses to a deterministic puzzle that
direct Forge AI can solve and the GRE/headless path cannot yet realize.

When a finding reaches that shape, switch to `docs/ai-solved-acceptance.md`:

- prove the puzzle directly through Forge AI
- require a terminal result check for lethal probes (`winnerSeat` / `loserSeat`)
- keep the fix at the generic bridge, prompt, action, or adapter seam
- avoid card-name, puzzle-name, or scenario-specific policy branches

If direct Forge AI cannot solve the fixture, keep it in scout triage. That is
still useful signal, but it is not a policy-realization probe yet.

Direct-red does not always mean the puzzle is illegal or that GRE lacks a
mapping. Forge AI can decline a legal line because its own candidate filters or
ability heuristics do not value that line in the current phase. Treat those as
solver-capability caveats: either reshape the fixture until direct AI chooses
the intended line, or file a separate advisor note. Do not promote them
as GRE policy-realization gaps.

Keep workflow automation gaps in the direct-green/GRE-green/headless/live-proof
path separate from probe-specific policy bugs. The former belongs in loop
tooling; the latter belongs with the policy-realization work.

## Run Shapes

Single known-bad seed:

```bash
SIMCLIENT_POLICY=forge-ai \
SIMCLIENT_OPPONENT_DECK="Aggro Sample" \
SIMCLIENT_MAX_TURNS=200 \
SIMCLIENT_GAME_TIMEOUT_SECONDS=900 \
just simclient --decks 'Control Sample' --seeds 3
```

Small seed range after a fix:

```bash
SIMCLIENT_POLICY=forge-ai \
SIMCLIENT_OPPONENT_DECK="Aggro Sample" \
SIMCLIENT_MAX_TURNS=200 \
SIMCLIENT_GAME_TIMEOUT_SECONDS=900 \
just simclient --decks 'Control Sample' --seeds 1..5
```

A Commander table of three or four decks, in seat order. Seat 1 is the synthetic
player, the others are Forge AIs; separate tables with `;`:

```bash
SIMCLIENT_POLICY=forge-ai \
SIMCLIENT_MAX_TURNS=160 \
SIMCLIENT_GAME_TIMEOUT_SECONDS=900 \
just simclient --tables 'Deck A,Deck B,Deck C,Deck D' --seeds 1,2 --card-catalog forge
```

Each table's stats row has a `table` object: who went out on which turn and why, the last
request to the synthetic player in seat 1 with the seats it was addressed to and the answer,
and the ending. It names a winner only when one player
is left; `human-out` means the synthetic player lost while others play on. `--variant commander`
plays ordinary deck rows as two-player Commander.

### Several people at one table

`--people-game` plays one Commander game with an independent synthetic person in every named
seat. Each connects to the in-process match runtime as a client does, receives only its own
seat's messages and answers from the advice for its own seat:

```bash
just simclient --card-catalog forge \
  --people-game 'seed=5 people=1,2,3 leave=2@12/1 drop=3@8 decks=commander/ghalta-stompy; commander/etali-burn; commander/sheoldred-sacrifice; commander/baneslayer-council'
```

- `decks` comes last: two to four decks in seat order, by `data/decks` name or `precon:<name>`
  for a preconstructed deck Forge ships.
- `people` names the seats with a person, from seat 1 on, and defaults to all of them. The rest are Forge AI.
- `leave`, `drop` and `rejoin` take `<seat>@<turn>` and happen at that player's first question from
  the turn on. `/<seat>` waits for another player's question instead. A dropped player without a
  `rejoin` comes back when the table waits for it. Seat 1 hosts the match, so it can only leave.
- A line without `seed` takes the run's `--seeds`. `--people-games <path>` reads a file of lines.

The game ends with a winner, a draw, or `human-out`: every person has lost and only AI seats remain.
`UnfinishedTable` is a finding: the row's `stall` names each
person with an open question, that question, and where the engine is. Every person's stream is also
judged alone by the stream checks of a deck row, without `library_knowledge` (nothing checks what a seat
is told about its own library), plus

| Check | Finding |
| --- | --- |
| `viewer_identity` | the seat got a hidden card of another player |
| `prev_state_received` | an update does not continue the last state the seat got |
| `addressed_to_receiver`, `question_to_one_seat` | a message reached a seat it is not for, or a question went to several |
| `no_question_when_out`, `silent_while_away` | a player who is out was asked something, or a dropped player still got messages |
| `game_ends_once`, `same_result_for_all` | a second result, or results that differ |
| `ends_without_winner` | no winner was named while a person was still in the game; with AI seats, judged only after a concession |
| `draw_by_rules` | a draw while two or more players were still alive |
| `event_happened` | an event of a line with its own `seed` never came due; with a seed from the run, `events` just says so |

Each row prints the line that replays it and a digest of every answer. When every seat is a person,
the same line gives the same digest. Forge AI in a seat of its own thinks against the clock, so
those games can differ. Each seat's messages are in `<row>.seat<n>.log`.

Scout mode for broad deck sweeps keeps going after per-game exceptions and writes `completionReason=exception` stats rows. This is the standalone tool default; use `--strict` when a matrix is acting as a regression gate:

```bash
SIMCLIENT_CONTINUE_ON_EXCEPTION=true just simclient --decks 'Deck A,Deck B,Deck C' --seeds 1..20
```

Simclient test lane:

```bash
just test-simclient
```

Resume or shard a sweep without changing row identity:

```bash
just simclient --decks 'Deck A,Deck B' --seeds 1..200 --resume
just simclient --decks 'Deck A,Deck B' --seeds 1..200 --shard-index 0 --shard-count 4
```

Use an absolute `--out-dir` for ad hoc inspection from Gradle until relative
path handling is tightened; the default `engine/build/simclient/` path is
safe through `just simclient`.

Quarantine known-bad cards during discovery without editing deck files:

```bash
SIMCLIENT_EXCLUDE_CARDS="Tinybones Joins Up,102468" \
  just simclient --decks 'Deck A,Deck B' --seeds 1..20
```

`data/simclient/quarantine.txt` is loaded by default when present. Put one exact
card name or numeric grpId per line. The default policy is `replace-basic`: remove
matching deck entries in memory and replace their count with the deck's most
common basic land. Use `SIMCLIENT_EXCLUDE_POLICY=skip-deck` or
`--exclude-policy skip-deck` when you want a clean sweep that omits any deck row
touching quarantined cards. A deck whose commander is quarantined is skipped under
either policy, because a basic land cannot replace it, and one skipped deck skips its
whole table.

## Autoplay Failure Compression

Use a repeatable autoplay failure to build a deterministic headless probe before
iterating in a graphical client:

1. Reduce the failure to the first wrong decision: prompt kind, source card,
   legal choices, chosen response, and expected response.
2. Write a minimal puzzle where the intended card play or block is the clear
   winning line. Remove unrelated choices and make the relevant resource or
   timing constraint decisive.
3. Run the puzzle with `forge-ai`. This exercises the active-game advisor and
   its normal greedy fallback. Check `aiChoseByPrompt` before attributing the
   submitted action to Forge rather than the fallback.
4. Run the same puzzle with `snapshot`. This exercises serialization,
   reconstruction, consultation, action matching, and response dispatch without
   a graphical client.
5. Assert the terminal result, the discriminating
   `promptProgressSamples[].decisionKind`, and advisor telemetry when decision
   parity matters. A win alone can hide cleanup, fallback, or an unrelated line.
6. Fix the generic prompt or action seam. Add a second mechanic or an ambiguous
   choice as a control when the fix could accidentally depend on action order.
7. Keep both headless lanes as regression probes. Return to the graphical client
   only for the final UI and transport smoke.

Most iterations therefore need no graphical client: autoplay discovers the
failure; the puzzle and the two policies reproduce, diagnose, and verify it.

Run the active-game `forge-ai` policy after the bug shape is known:

```bash
SIMCLIENT_POLICY=forge-ai \
SIMCLIENT_MAX_TURNS=3 \
SIMCLIENT_GAME_TIMEOUT_SECONDS=120 \
just simclient --puzzles extinction-event-choice.pzl --seeds 1
```

Run the same forced position from reconstructed state:

```bash
SIMCLIENT_POLICY=snapshot \
SIMCLIENT_MAX_TURNS=3 \
SIMCLIENT_GAME_TIMEOUT_SECONDS=120 \
just simclient --puzzles extinction-event-choice.pzl --seeds 1
```

`forge-ai` uses the shared `PromptDecisionAdvisor` on the active game, then
retains simclient's retry suppression, strategic fallback, and submission when
the advisor returns an unavailable result. Its `aiChoseByPrompt` and
`advisorUnavailableByReason` telemetry separate those paths. `snapshot`
serializes the position, hydrates an isolated game, consults the same Copilot
decision service, then passes its desired `SimDecision` directly to
`SimDecisionSubmitter`. Simclient retains whole-decision submission, retry
suppression and prompt-complete fallback. Both hosts send the messages of
`SimDecisionEncoder`; Copilot's stepwise delivery is not exercised here.

`snapshot-shadow` compares the active and reconstructed advisors' desired
decisions semantically. Forge AI decides partly at random, so on a difference it
asks each side four times; the difference is repeatable when no answer occurs on
both sides, and noise otherwise. Per-game stats retain fidelity grades,
unavailable reasons, relevant import findings, semantic agreement counts, and
every repeatable difference. The run summary groups those by prompt type and
cause: how the snapshot answered and which parts of the rebuilt board differ from
the live one. It compares decisions, not their encoding or delivery.

A listed board part is a lead, not proof: several parts can differ at once.
Hands and libraries are not compared, so "same board" does not rule them out.

Simclient writes per-game artifacts under `engine/build/simclient/`:

- `*.stats.json` is the first stop.
- `*.log` is useful after the stats identify the first repeated prompt, action, or object id pattern.
- `*.meta.json` records `source: simclient`, the `runKind` tag (`deck`, `puzzle`,
  or another synthetic caller), and any quarantine overlay. The neutral
  `leyline.tooling.artifact` package owns this paired lifecycle and acceptance
  uses the same interface for optional diagnostic ingestion.
- `summary.json` groups row outcomes by `failureClass`.

## Stats First

A concession used to end a stalled game can still produce `gameOver=true`.
Count natural finishes by `completionReason`. Greedy accepts an optional action
until three identical optional-action and selection cycles return to the same
offer without visible progress. It then declines the next offer. A changed
source, a changed selection list or an intervening game action breaks the cycle.
This only changes the synthetic player's choice.

Start with these fields in `*.stats.json`:

- `completionReason`: `natural`, `turn-stall`, timeout, validation failure.
- `failureClass`: derived grouping for dashboards (`natural`, `exception`, `wall-timeout`, `validation`, `prompt-route`, `max-turns`, etc.).
- `winnerSeat`, `finalLifeBySeat`, `finalStatusBySeat`: did the game really finish, or did cleanup decide it?
- `iterations`, `totalMessages`: high values imply loops or stalled progress.
- `promptHistogram`: which GRE prompt type dominates.
- `promptRequestsByKind`: Forge prompt semantic shape, including prompts that never became GRE prompts.
- `promptRequestSamplesByKind`: shortest route to the message text that matters.
- `aiConsultedByPrompt`, `aiChoseByPrompt`: advisor coverage and fallback pressure.
- `snapshotFidelityGrades`, `snapshotImportFindings`: reconstructed-state
  confidence and prompt-relevant import findings.
- `snapshotDecisionSources`: desired decisions attributed to Forge AI,
  prompt-derived defaults, or the narrow Copilot safeguard.
- `advisorUnavailableByReason`: explicit reasons no desired decision was
  deliverable.
- `snapshotSemanticAgreement`: active versus reconstructed desired-decision
  agreement per prompt type.
- `snapshotDifferences`: every repeatable difference, with both sides' answers and
  the board entries only one side has.
- `targetChoiceCounts`, `targetChoiceSamples`: repeated target fingerprints.
- `simFindings`: derived warnings such as repeated target-choice replay suspects.
- `stalledPrompt`, `stalledFingerprint`: last repeated client-visible prompt. On a
  `wall-timeout` or `exception` row, the prompt that was open when the game stopped, or
  `IdleNoUnhandledPrompt` when the driver had answered and the engine did not come back;
  such a row also keeps `iterations`, `promptProgressSamples`, `warnsByLogger`,
  `logErrorSamples` and `decisionOutcomes` up to that point, and its `errorsByType` counts
  the errors the game logged as well as the timeout or exception that ended the row.
- `warnsByLogger`, `errorsByType`, `validationViolationsByCheck`: direct failure signals.
  JVM errors and failed asynchronous evaluations printed directly by the row
  runner or game loop also count as strict findings, even when the game finishes naturally.
- `aiTimeoutsByDecision`: Forge AI searches that ran past their time limit, by decision.
- `exceptionMessage`, `exceptionStackTop`: root cause when scout mode converted a crash into a stats row.
- `deckOverlay`, `opponentDeckOverlay`, `moreDeckOverlays`: in-memory quarantine applied to a
  deck row; the last lists seats 3 and 4 of a table.
- `offerDiff`: each published priority window compared with Forge's ability
  enumeration (`leyline.bridge.OfferDiff`). Findings are grouped by bucket,
  card, zone and Forge API type, with the number of windows each appeared in:
  `EnumerationGap` (Forge lists the play, Leyline never built a candidate),
  `ProjectionDrop` (a candidate that became no offer), `Unaccounted` (a
  candidate Forge does not list that the window neither offered nor named a
  reason for), `OfferedInactive` and `OfferedNotInForge`. Every candidate ends
  active, inactive or under a named `OfferSuppression` (`NotPlayableNow`,
  `SameAction`, `AdditionalCostChoice`); a dropped candidate under a
  suppression has the `Suppressed` rule. Each finding names the
  `OfferDiffRule` that explains it; a finding without a rule fails `--strict`,
  as does a comparison that threw. A window is compared only after it is
  published.
  `--no-offer-diff` turns the comparison off.
- `promptRouteFindings`: prompt routes that name a GRE request type the client
  received fewer times than Forge asked (`wrong_req`, `swallowed_auto_resolve`,
  `defaulted_timeout`), or that share one request type with another route
  (`same_gre_route_unverified`, informational). If the bridge has evicted earlier
  calls, `incomplete_history` reports total and retained calls in the count fields.
  A partial history cannot verify a whole game. Deficits and incomplete checks
  fail strict mode. The route auditor judges routing, policy
  defaults and option gaps, never whether an answer the policy gave was right.
- `automaticAnswersByRule`: choices answered without asking, by the
  `AutomaticAnswerRule` that says why no choice was lost. An automatic answer
  without a rule is an `unnamedDefaultAnswers` entry and fails `--strict`.
- `promptOptionGaps`: player choices lost between the options Forge passed and
  the prompt the player saw, keyed `<gap> | <asking Forge code> | <promptType> | <semantic>`.
  `HiddenCandidates` are options in a zone the prompt family cannot show the
  chooser, `UnmappedValue` are values with no protocol representation,
  `FamilyMisfit` is a prompt family that could not fit Forge's options, so the
  player was asked a plain choice over every option instead, and `MissingLabel`
  is an ability or card without a catalog row, so the prompt was asked by name
  or without that row. Section headers
  drop under a named rule and are not gaps. Any gap fails `--strict` unless the
  run names a known-gaps list.

Use logs only after stats tell you what to search for.

### Known gaps

`--known-gaps <file>` judges every strict finding of the run against a
checked-in list, with or without `--strict`; repeat it to read several lists as
one. The run fails on a finding no list names, on a malformed list or a gap
listed twice and, unless it is a shard or a resumed run, on a listed gap it did
not observe. Each line is one sorted gap key followed by its issue,
`<key> #<issue>`; lines that start with `# ` are comments. A prompt option gap's
key is `<gap> | <asking Forge code> | <promptType> | <semantic>`, an unnamed
offer difference uses the card-pool key below, and every other finding starts
with its kind (`Exception`, `Timeout`, `UnfinishedTable`, `Validation`, `LogError`,
`UnnamedDefaultAnswer`, `AbilityRowMismatch`, `AmbiguousActionCatalog`,
`OfferFailure`, `AiTimeout`, `AnnotationDetailKey`). Every run writes the keys it observed in that format to
`gaps.txt` in the output directory, adding to the file a shard or resumed run
finds there. Copy a new gap's line from it and replace its `#?` with the
tracking issue's number. The lists only shrink unless a change adds a gap
together with its issue.

### Regression checks and nightly exploration

Extended runs focused regressions. Nightly runs the same strict checks over
the full lists. To replay a nightly sweep, omit the file argument below.
The workflow summary gives the revision and command; failed runs keep the
results and gap keys for 14 days.

| Extended command | Also checked in both runs |
|---|---|
| `just simclient-gate data/simclient/regression-decks.txt` | All gate puzzles |
| `just offer-diff-gate data/offer-diff-pool/regressions.txt` | Every applicable zone |
| `just affordability-gate data/offer-diff-pool/regressions.txt` | All payment cards and mana bases |
| `just play-probe-gate data/offer-diff-pool/regressions.txt` | All companion states, repeat and follow-up plays |

Promote a new finding to a small reproducer in both runs: add a gate puzzle,
a companion state or a card in both lists. The known-gaps files are shared, so
an accepted finding must reproduce in **both** runs or the stale entry fails CI.

`just simclient-gate` runs `data/simclient/simclient-gate-decks.txt` by default.
Extended selects the prompt-route and cascade/discover decks instead of the
full deck matrix. Both use seed 1 with greedy policy, the
Forge card catalog and a 20-turn cap, plus puzzle rows added with
`--also-puzzles`. Prompt option gaps are listed in
`data/simclient/known-prompt-option-gaps.txt`, annotation detail keys a
protocol page does not list in `data/simclient/known-annotation-detail-keys.txt`,
and every other finding in `data/simclient/known-gaps.txt`. Every stream check
accepts a pair on the detail-key list, so the gate is what proves the pair is
still emitted: each listed pair has a gate puzzle row that reaches it. A greedy deck row repeats at a fixed seed.
The opponent's Forge AI has a wall-clock limit per decision. A decision cut short
by it is an `AiTimeout` finding, so a slow runner fails by name instead of
silently playing a different game. Every listed offer difference also has a gate
puzzle row that reaches it on every run. The gate ignores the quarantine file so
that its decks stay fixed.

`just simclient-people-gate` plays the games in `data/simclient/people-gate.txt` on every pull
request, in the same CI job: three or four people with small decks, at fixed seeds. The `Nightly` workflow
plays the 20 real-deck games of `data/simclient/people-nightly.txt`, some with Forge AI at the
table, with its run number as the seed. Its summary gives the revision and, for every failed game,
the line that replays it. `just simclient-people-nightly <seed>` plays them all locally.

### Card pool checks

To check one card list against Forge's enumeration without playing games,
`just offer-diff-pool --cards-file <file>` builds one state per card and zone
it can occupy, with mana of every colour. Only a card that can be a commander
starts in the command zone. Each state compares its single priority window and
writes a verdict per card and zone plus coverage: the cards for which Forge
listed a play beyond the ordinary hand cast. A state that publishes other than
one window, or whose card Forge does not know, is an error. A known card that
is not in its zone at the window, such as an Aura with nothing to enchant, is
`NotPlaceable`; a split card or a Room is found by either face's name. The run exits non-zero when every state errored. Every gap,
in the known-gaps line format, goes to `gaps.txt` in the output directory.

`just offer-diff-gate` is the strict form. It defaults to
`data/offer-diff-pool/cards.txt`, a fixed pool of cards whose plays go beyond
the ordinary cast, with the Forge card catalog. It fails on a gap
`data/offer-diff-pool/known-gaps.txt` does not list and on a listed gap that
no longer reproduces, so the list only shrinks unless a change adds a gap
together with its issue. Each line is one sorted gap key followed by its
issue, `<card> | <zone> | <bucket> | <api type> | <ability> #<issue>`; copy a
new gap's line from `gaps.txt`. The card pool covers single-window states.
Mana and activated abilities keep their multiplicity in that comparison: one
published binding cannot stand in for two otherwise identical abilities.
Forge's reference includes cards in another player's hand only when Forge
grants a play permission on them.

The strict command also runs a small panel of interacting boards: default
priority with and without a payable spell, a named Room door and an opposing
restriction, a granted price, access to an opposing hand, restricted and
repeated mana abilities, and an iterative payment with cancellation. The
Room verdict compares the chosen door with the named card, independently of
Forge's cast-start verdict. The panel validates the emitted message stream,
and writes failed witnesses and unnamed offer differences to `witness-gaps.txt`
alongside mismatches from its explicit expectations. Each exception in
`data/offer-diff-pool/witness-gaps.txt` covers one board and outcome; a new or
stale mismatch fails the gate.

`--affordability` replaces the diff with a check of offer affordability. An
action's mana is offered when Forge's test payment (`ActionAvailability.canPayMana`)
pays it, so a play the estimate pays and the payment fails is offered and does
nothing. The mode adds a Gilded Lotus and an Arcane Signet to each state and,
for each of the card's plays, compares the estimate with the automatic payment,
both taking the largest cost reduction the board allows (Emerge and Offering
casts, whose payment sacrifices, are left out), on the mana bases in
`CardPoolOfferDiff.MANA_BASES`: every source, one kind of source alone, every
source but one kind, each at the board's life and at 1 life. A base taps the
other sources in the one game. Each disagreeing play is one line,
`<card> | <zone> | <direction> | <play> | <bases> #<issue>`: `EstimateOnly`
(offered while the payment fails), `PaymentOnly` (a payable play not offered)
or `ProbeError`. `just affordability-gate` runs it over
`data/offer-diff-pool/cards.txt` and `data/offer-diff-pool/payment-cards.txt` against
`data/offer-diff-pool/affordability-known-gaps.txt`.

`--payment-parity` compares each offered play's `autoTapSolution` with the
sources the automatic payment taps on the same state: the seat's controller pays
Forge's adjusted cost through `applyManaToCost`, as a cast's payment does, and
the board, mana pool and life are put back after each payment. The mode adds
mana rocks, a mana creature and utility lands to each state and runs every play
of the card on the bases in `CardPoolPaymentParity.BASES`. A row's verdict is
`Agree`, `Differs` (same count, other cards), `OfferTapsMore`, `OfferTapsFewer`,
`NoSolution` (none offered, the payment taps a source), `SolutionUnpaid` (offered, the
payment fails), `SelfTap` (the solution taps the source of a `{T}` ability) or
`NeitherPays`; a row whose payment tapped a source that added no mana is also a
`DeadSource` line in `gaps.txt`. Emerge and Offering casts are skipped: their
reduction is the player's choice. The source of a `{T}` ability is tapped before
the payment, as Forge pays a tap cost before the mana. `just payment-parity`
runs it over `data/offer-diff-pool/cards.txt` plus `payment-cards.txt` and, with
`--strict`, fails on a row where the offer does not state the payment made
(`SelfTap`, `Differs`, `OfferTapsMore`, `OfferTapsFewer`, `SolutionUnpaid`,
`NoSolution`) unless `payment-known-gaps.txt` lists it: every active play whose
payment taps a source carries a solution, whichever cast path offers it.
Dead-source rows are reported in `gaps.txt` without failing: a dead source is
Forge's choice of source.

`just play-probe` takes the plays the offer diff only compares. For each state
of a card list, plus the companion states in a `--states-file`, it takes every
play the state's first window offers for the card under test, in a fixed
order, one game per play, through the match connection, with both libraries
padded to 20 cards and a turn limit far past every row. A permanent whose
ability removes counters as a cost starts with enough of them, unless its
state sets counters itself. The probe answers every prompt from the request
alone with the greedy policy's first legal answer, answering what the request
states in full: a selection that allows none takes its first option, a cost
selection takes as many as it allows, and a static list sent without ids takes
the list's default (as the greedy policy does everywhere). It passes priority until the stack is empty. Then it
takes the same play again, on the player's next turn when a permanent's play
is not offered again this turn, and the first play offered on an object the
play created or changed. A play that wins the game has settled there.

A play fails on an exception, a wall timeout, the game ending other than by
the play winning it, a prompt family the policy cannot answer from the
request, an answer the engine threw on, a request that keeps coming back
unchanged straight after its answer (`Rejected`; one effect may ask the same
question a few times, such as a colour for each mana), a stall (including an
engine that waits with no request out), a play that changed nothing the client
sees (on the state as built, a mana ability that added no mana), a window that
offers two plays with one identity, an AI decision that ran out of time, and
on each stream check violation, logged error, unnamed automatic answer (a
policy default, or a fallback outside the game thread or inside a
non-interactive scope, that no rule names), prompt option gap or ability
identity mismatch whose count grew after the first window, and on an unnamed
offer difference the first window did not have. A yes/no request is accepted a
few times in a step and then declined, which ends a legal loop such as "you
may repeat this process"; asked again after that, it is `Repeated`. A play
that changed nothing is retried in fresh games with up to three other answers
(another number, more targets or selections, the next option); the first that
finds nothing is the row's result, and the row's `variant` names it. A
stream check violation's detail is the checker's message. Each row shuts its
game down and waits for the engine thread to end; one still running is a
`Runaway` finding. A play Forge allows that the window does not offer is the
offer diff's finding. The run logs at WARN unless `--verbose`. Results go to
`engine/build/play-probe/`. Each row of `results.jsonl` and `summary.json`'s
`abilityLookups` also list the ability identity lookups the play caused that
were not a clean answer (a missed lookup, a fallback source), as information,
not findings.

A companion state is one line, `<card>[|<modifier>...] :: <zone>`, followed by
`:: <puzzle key>=<card>;<card>` fields that put cards before the board's own
entries for that key and `:: first=<card>` fields whose companion's first
offered play is taken and settled before the card under test's plays. Cards
and modifiers use puzzle card syntax, such as `T:the_blackjack` for a token or
`Counters:STORAGE=3`.

`just play-probe-gate` runs `data/offer-diff-pool/cards.txt` and
`data/offer-diff-pool/play-states.txt` with the Forge card catalog against
`data/offer-diff-pool/play-known-gaps.txt`, in the offer gate's line format:
`<card> | <zone> | <play> | <kind> | <detail> #<issue>`. A step after the play
prefixes its kind with `Again` or `FollowUp`.

Optional-cost coverage: set `SIMCLIENT_ACCEPT_OPTIONAL_COSTS=true` when a deck
or puzzle needs greedy policy to accept optional costs instead of declining
them.

## Failure Taxonomy

Playback or session ordering:

- Symptom: validation complains about non-monotonic `msgId` or `gameStateId`.
- Stats may look normal until validation fails.
- Look for queued playback bundles sent after a newer caller bundle.
- Fix seam: playback draining and session send ordering.

Prompt-shape misroute:

- Symptom: an ordinary choice becomes a `SelectTargetsReq`, often with `sourceId=0` or no real card source.
- Stats: `promptRequestsByKind` shows generic/select prompts while `promptHistogram` shows targeting.
- Fix seam: `PromptSemantic` assignment or bound-route fallback.

Target submit mismatch:

- Symptom: repeated target prompt with `SubmitTargetsResp=Success` but no resolution progress.
- Stats: one `targetChoiceCounts` key dominates.
- Logs: same source and target recur with stable source id.
- Fix seam: player/object reverse mapping, target index conversion, or candidate identity.

Engine replay loop:

- Symptom: object instance ids keep increasing while the same card or copy repeats.
- Stats: one source card dominates target choices or prompt counts.
- Stats: `simFindings` reports `replay-loop-suspect` once a target-choice fingerprint reaches the repeat threshold.
- Logs: repeated zone transfer from the same zone into stack, then back again.
- Fix seam: engine lifecycle cleanup, one-shot effect removal, cast-from-zone state.
- Guardrail: any one-shot playable object can produce this, including `MayPlay`, remembered-card, cast-from-non-hand, exile-until-end-of-turn, command-zone temporary permission, copy-and-cast, or prepared-spell effects.
- Manual suspicion threshold: repeated source grpId above roughly ten choices in one turn, increasing stack object ids for the same grpId, or high same-turn iterations while actions still appear to progress.

Advisor action loop:

- Symptom: repeated `ActionsAvailableReq`, same action selected, no meaningful state change.
- Stats: `aiConsultedByPrompt.ActionsAvailableReq` high, `aiChoseByPrompt` low or repeating.
- Fix seam: advisor adapter confidence, bad-action suppression, fallback behavior.

Unsafe autoresolve:

- Symptom: simclient passes, but a legal gameplay choice was defaulted without a client prompt.
- Stats: `promptRequestsByKind` includes `confirm|Generic` or another generic multi-option prompt.
- Fix seam: prompt semantic, adapter, or at minimum a WARN so the run is not silent.

Natural but bad play:

- Symptom: all games complete, but win rate or play pattern is obviously poor.
- Stats: no stall fingerprint; advisor choices are valid but strategically weak.
- Fix seam: advisor heuristic. Do not treat it as a protocol or engine bug without a repeated mechanical fingerprint.

## Inspection Order

1. Read `completionReason`, `iterations`, and `promptHistogram`.
2. Check `promptRequestsByKind` and `promptRequestSamplesByKind` for swallowed Forge prompts.
3. Check `aiConsultedByPrompt` versus `aiChoseByPrompt`.
4. Check `targetChoiceCounts` for one repeated source/target pair.
5. Check `simFindings` for `replay-loop-suspect` before waiting for the 200-iteration fuse.
6. If stalled, search the log for the source id, ability grpId, or prompt sample.
7. Map grpIds to card names and ability text.
8. Read the Forge card script for the source card.
9. Patch the narrow seam and rerun the same seed.

Useful quick summary once a deck pair has run:

```bash
jq -r '[.seed,.completionReason,.winnerSeat,.turn,.iterations] | @tsv' \
  engine/build/simclient/Control-Sample-vs-Aggro-Sample-s*.stats.json
```

For a specific repeated card source:

```bash
jq -r '.targetChoiceCounts // {} | to_entries[] | select(.key | contains("59671"))' \
  engine/build/simclient/*.stats.json
```

## Deck Runs Versus Puzzles

Use deck runs when:

- You are discovering unknown failure classes.
- Advisor behavior and card-pool interaction matter.
- You need fixed-seed before/after comparisons.
- You suspect a recurring pattern but do not know the seam yet.

Use puzzles when:

- A deck run already found the exact card or prompt shape.
- You need a minimal regression fixture.
- The test depends on library order, opening state, or a single prompt.
- You want to verify instrumentation, logging, or warning behavior.

Puzzle libraries are ordered. `humanlibrary=A;B;C` means the fixture can force top-of-library mechanics without relying on shuffles. This is powerful for cascade, discover, scry, draw, and prompt reproduction. Keep the puzzle minimal: only the cards needed to reach the seam.

## Fixed-Seed Comparisons

A fixed seed replays the same game on an idle machine. Under CPU load, the
same deck, seed and policy can still play a different game. These inputs
depend on wall-clock time or thread scheduling:

- Forge AI stops its attack, block and spell-choice searches after
  `Game.AI_TIMEOUT` seconds and keeps what it decided so far. Simclient and
  other headless runs raise the limit to 60 seconds through
  `EngineSettings.aiTimeoutSeconds`; hosts that play against people keep
  Forge's default of 5. Each search that still runs out of time appears in the
  row stats as `aiTimeoutsByDecision` and in the row summary as `aiTimeouts=`.
  A row that differs between two runs without a recorded AI timeout points at
  another load channel.
- Harness waits in `MatchFlowHarness` and the bridge's action timeout have
  fixed limits. Those that can span a Forge AI decision use
  `MatchFlowHarness.GAMEPLAY_WAIT_MS`, the AI limit plus a margin, so a slow
  search is cut short by Forge before the wait fails the row. A wait that runs
  out still fails the row.
- A bridge prompt that times out answers with its default option.

Forge applies the AI's parallel forced-attack checks in attacker order and
orders simultaneous triggers deterministically, so neither depends on load.

Two runs of one commit give byte-identical game logs for the greedy policy on
the Forge catalog, every `data/decks` deck at seed 1. Forge reports some
simultaneous changes in an order that changes between JVM runs; the frame
collector puts them in an order the game defines, and a seeded match draws its
die roll from its own seed.

`just seed-diff <base>` shows whether a change, such as a refactor, alters
fixed-seed games. It plays that matrix on `<base>` in a temporary worktree and
then on the working tree, one after the other, and prints each game whose log
differs with its first differing message. It exits 0 when no game differs, 1
when one does and 2 when a run fails. Logs stay under `engine/build/seed-diff/`.
Without `<base>` it compares against the merge-base of `HEAD` and
`origin/main`, so a fetch that moves `origin/main` adds nothing. With `<base>`
it prints the commit `<base>` resolves to and warns when that commit is not an
ancestor of `HEAD`, since that commit's own changes then count as differences.
Run it with no other simclient sweep, Gradle test
task or heavy JVM process at the same time; the Forge AI on seat 2 still stops
its searches on a wall-clock limit.

`just seed-history` shows whether a seeded game depends on the games its JVM
played before it, for example through a process-wide cache that draws from the
running game's random stream when it fills. It plays the same matrix on the
working tree twice, each run in its own JVM: first in file order, then in
reversed order, and prints each game whose log differs. `just seed-history
same` plays file order both times, which shows what differs between two runs
regardless of order. Exit codes match `seed-diff`; logs stay under
`engine/build/seed-history/`, and the same caution about other heavy work
applies. `just catalog-parity` makes the same check on its ten games in CI: its
repeat run plays them in reversed order.

### Open work

The same seed and inputs should play the same game at any machine load:

1. Replace the AI's wall-clock limit with a work limit, such as a count of
   evaluated options, so a decision does not depend on machine speed. This
   needs a change in the Forge fork.
2. Make harness waits finish on engine progress: a pending prompt, a state
   change or an idle game loop, instead of a wall-clock limit sized to outlast
   the AI. Keep a wall-clock limit only as a stall guard, and record in the
   row stats when it fired.
3. Add a check that runs the same seeds in two parallel sweeps and lists the
   rows that differ.

## Fix Criteria

A fix is ready to broaden when:

- The exact seed or puzzle reproducer completes naturally or fails for a new, understood reason.
- The original fingerprint collapses: prompt count drops, target choice domination disappears, or validation failure goes away.
- Focused tests for the touched seam pass.
- A small fixed seed range has no new stall class.

Do not judge an engine or prompt fix by win rate first. Win rate is useful after the mechanical failure is gone.

## What To Commit

Keep commits shaped by failure class:

- Playback/session ordering fix plus its focused test.
- Prompt semantic/classifier fix plus prompt/classifier tests.
- Advisor adapter change plus fixed-seed simclient evidence.
- Puzzle fixture plus the code/logging behavior it verifies.

Avoid bundling deck tuning with engine or prompt fixes. A better deck can hide a broken seam.

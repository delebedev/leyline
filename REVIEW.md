# Review guide

What to flag on a Leyline pull request, and what to leave alone. It applies to
every reviewer, human or tool. [AGENTS.md](AGENTS.md) owns the build, test,
proof-scope and content rules; this file says how to judge a change against
them.

Leyline is the shared gameplay engine behind its protocol heads: Forge bridge,
match runtime, state projection and protocol emission. Priority order is
playable behavior, then protocol fidelity, then broader conformance.

## How to review

- Treat the PR's **What changes** and **Evidence** sections as claims, not
  proof. Each Claim needs a repository handle (test, puzzle, acceptance
  scenario, conformance contract) that would fail without the change and ran
  on the reviewed commit, or the gap is disclosed. Claims wider than their
  proof make one finding for the whole description. Ask to narrow them, unless
  the gap is one listed under [Tests as proof](#tests-as-proof).
- When the linked issue lists **Done when**, the PR has one Claim per item it
  finishes; tick each Claim against its item. Items under **Left out** are
  deliberately excluded. `Closes` belongs only on the PR that finishes the
  issue; partial or stacked work uses `Refs`.
- When the change implements externally defined behavior (card rules text,
  Comprehensive Rules, Forge behavior), check it against that source. Issue
  text, PR prose and tests often repeat one paraphrase, so their agreement
  proves nothing. Restate the source and the code as one concrete before/after
  and compare them. Small wording changes invert behavior: actor versus target,
  "can't act" versus "can't be acted on", may versus must.
- A pull request labelled `refactoring` states the result of
  `just seed-diff` against its base: no game differs, or each differing game
  is explained. A difference the description does not explain is a finding.
- Read whole changed files plus their callers, twins and tests. Do not infer a
  bug from a suspicious shape; trace the failing path and state the consequence.
- Read the `AGENTS.md` nearest each changed file, then the authority for the
  touched owner:
  - module boundaries and ownership: `docs/architecture.md`,
    `docs/principles-design.md`, `docs/decisions/`;
  - engine and threading: `engine/AGENTS.md`, `docs/bridge-threading.md`,
    `docs/forge-api-concepts.md`;
  - tests: `engine/src/test/kotlin/leyline/AGENTS.md`;
  - documentation: `docs/principles-documentation.md`;
  - protocol obligations: `docs/protocol-conformance.md` and
    `conformance/contracts/`.
- For a change to prompt, action, annotation or game-object emission, check it
  against the **Contract** section of the entity's page under `docs/protocol/`
  and its row and exceptions in `docs/protocol/implementation.md`. A `compat`
  exception or a Leyline-defined shape listed there is not a violation. A
  *(provisional)* statement holds only in the scope it names; do not require
  it of sibling branches. An emission change that contradicts a statement
  without updating the page or the map is a finding.

## Severity

- **Blocking:** fix before merge. Security exposure, data loss and a broadly
  broken shipped path are the extreme of this level, not a separate one.
- **Should fix:** something goes wrong today, but it need not hold the merge.
  Report it; the author may defer it with a stated reason.
- Nothing below that. Where a tool has Important and Nit levels, Blocking is
  Important and Should fix is Nit.
- **Copilot faults** block only when they harm a person in a game: a wrong hint,
  an action or timeout answer they did not ask for, damage to their live game,
  or a computer opponent that fails on ordinary boards. Leaks, data loss and
  content rules block as always. All others are Should fix, even if listed
  under Blocking. Do not report a difference on a board rebuilt from a supplied game
  state when it needs one particular rare card.

Each finding names the file and line, the failing scenario, its consequence and
the smallest credible fix. One root cause gets one finding. Zero findings is a
valid review.

## Blocking

- **Wrong behavior.** Logic errors, null paths, double processing, leaked
  state. Behavior that contradicts the source rules or the PR's Claim. Requested
  behavior that is missing or only partly delivered and not listed under Left
  out.
- **Lifecycle holes.** Retry, duplicate submission, already-resolved state,
  timeout, cancellation, teardown and late responses. One owner controls each
  pending interaction; a failure must not release or mutate another
  interaction's lifecycle. State that crosses engine, coordinator, session or
  transport follows `docs/bridge-threading.md`.
- **Twins that drift.** A change breaks the contract a matched pair shares and
  leaves the counterpart behind: checked and permissive builders, fast and slow
  paths, encode and decode, request and response, forward and inverse maps. A
  one-sided change that keeps or restores the shared contract is fine.
- **Boundary breaks.** Dependencies against the module direction that
  `PackageLayeringTest` enforces. Transport identity inside the engine. Live
  Forge objects escaping the bridge instead of immutable projected values. Game
  rules re-implemented outside Forge.
- **Protocol drift.** A new or changed prompt, action, annotation or object
  matches its siblings in field presence, identity and instance-id
  reallocation, ordering, lifecycle and retirement, not only in type name.
  Loosening a conformance contract to make it pass is blocking.
  For a wrong, unclear or missing gameplay question or offer, require three
  PR lines: contract, we send, page shows. Block on wording or controls that
  leave the request out of contract. For an invented request, the PR must say
  the contract has no request for that kind of decision.
- **A new request in an existing flow.** A change that adds a request
  between two steps that used to follow each other without one gives every
  automated answerer an explicit, legal answer so no run stalls ("let the
  game decide", never "the first id"): `DefaultDecisions` and
  `PromptDecisionValidator`, the session harness's pass helpers, the
  acceptance runner and the timeout path. Keep the old outcome when it was
  correct. When the fault was that the game acted without asking, a different
  legal answer is fine. The PR states the answer, what changes in automated
  games, and which consumers outside this repository answer requests
  automatically (the browser host's journey support).
- **A removed or redefined field.** A change that stops sending a field, or
  changes what it means, names every reader of it, the browser host's views
  included, in the PR. A reader the change leaves dead or wrong is a coupled
  change in that consumer, made before the change reaches it.
- **Disabled stream invariants.** A test that turns off a
  `ValidatingMessageSink` invariant without saying why that invariant is out of
  scope.
- **Unproved load-bearing claim.** The only proof of a Claim cannot fail for the
  claimed reason: the assertion is never reached, an empty collection is
  iterated, or a missing fixture skips silently. A feature that does not work
  end to end is not finished, whatever the tests say.
- **Content rules.** Anything that breaks the AGENTS.md public-repository rules,
  in code, docs, commit messages or PR text.

## Should fix

Name what goes wrong today: the command, input, card or flow and the wrong
result. A reachable failure counts even if nobody has hit it yet. "Could drift",
"may mislead" and "could also assert" alone are not findings. Two items below
count without a wrong result: orphaned code and a changed player path that no
check runs. Name the code or the path.

### Scope and seams

- A card- or scenario-specific fix, or a fix in one caller, where the shared
  seam stays broken. Name another card or flow that still fails.
- A player-visible change or a second product decision that the description
  leaves out, or a wrong `Closes`.

### Tests as proof

- A check that cannot fail for its claim: a hand-written case list that omits
  the new case, assertions lost in a move, ordered behavior asserted as
  unordered contents, or a unit test claiming an integration outcome.
- A changed player path that no check runs.
- An uncovered case that could end a game, leak hidden or private information,
  lose work or take away a choice. Name the card or flow.

### Codebase coherence

- Copies of a rule, protocol semantic or state transition that already give
  different answers. Name the input. Identical copies count only when they
  break a boundary listed under Blocking.
- Code the change orphaned, including old paths and terms a migration left
  behind and the tests that keep them alive. Make it one combined finding.

### Documentation

- A false instruction that does harm when followed. Name the wrong result.
- A protocol statement the change breaks without updating the page or the map.

## Do not report

- Anything CI enforces: formatting, ktlint, detekt, docs links, package
  layering.
- Naming preference, import order, speculative performance, future
  extensibility, or a design-smell label.
- On their own: a wrapper with one caller, an API wider than its callers need,
  redundant tests, identical copies, or a missing contract where a Kotlin test
  already proves the behavior.
- Issues the change neither introduces nor exposes.
- Missing live-client or full-game proof when the AGENTS.md proof scope does
  not require it.
- Generated or third-party content: `forge/` submodule internals (review only
  the pin change and its stated reason) and
  `proto/src/main/proto/messages.proto` (review `proto/rename-map.sed`
  instead).
- Who or what wrote the code. Judge the change, not its authorship.

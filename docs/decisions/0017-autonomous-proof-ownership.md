---
summary: "ADR: share prompt decisions while keeping proof execution and host realization separate."
read_when:
  - "changing simclient or Copilot prompt decision routing"
  - "changing how a prompt decision is encoded as a client response"
  - "changing synthetic log or metadata artifact ownership"
  - "choosing between Forge-AI, headless acceptance, live-client, or conformance proof"
---
# ADR 0017: Separate Prompt Decisions From Proof Execution

## Status

Accepted and implemented. Amended: response encoding is now shared. The first
version left it to each host.

## Context

Simclient and Copilot both need the same answer to a GRE prompt, but they do not
have the same host responsibilities. Simclient owns retry suppression,
strategic fallback, telemetry, whole-selection submission, and synthetic game
output. Copilot owns incremental target/combat convergence, proposal metadata,
and native delivery. Headless acceptance owns deterministic
YAML execution through `MatchFlowHarness`. Live acceptance owns native-client
delivery. Conformance owns protocol comparison.

The old split duplicated prompt-family selection in the two autonomous hosts and
left synthetic log framing, metadata, and ingestion attached to simclient even
when acceptance emitted the same artifact shape.

## Decision

`PromptDecisionAdvisor` is the one internal prompt-family authority shared by
simclient and Copilot. It returns either a complete desired `SimDecision` with a
source (`ForgeAi` or `Default`) or an `Unavailable` result with one of
`UnsupportedPrompt`, `NoForgeChoice`, `RejectedAttempt`, or `ConsultFailed`.
Simclient records unavailable reasons before using its host fallback. Copilot
turns an unavailable result into an `unrealizable` proposal unless its explicit
main-phase proactive-permanent host safeguard applies. That host choice is
reported separately as `CopilotSafeguard`.

`PromptDecisionAdvisor` validates every decision it chooses against the legal
response domain of the prompt, from Forge AI or a default alike. Copilot's own
host choices (the safeguard, the starting player, a distribution) and supplied
decisions do not pass through it.

The strategy is Forge AI's alone. Copilot rebuilds the board and translates the
answer; it does not improve on it, because a second strategy would hide faults in
the rebuilt board and drift from Forge. The rule binds new code. Three choices
of our own predate it. The main-phase safeguard is accepted. The other two are
fallbacks for when Forge AI leaves a required answer open, and are debt: filling
missing required targets with the opponent's first
(`ForgeAiPolicy.selectTargetPlan`) and naming the seat's most common colour
(`prominentOwnColors`). The starting player and a distribution are plain legal
defaults, not strategy.

`SimDecisionEncoder` is the one encoding of a `SimDecision` as native responses.
Simclient and Copilot both send its messages, so a simclient game tests the
bytes a consult returns, and an answer added for one host works in the other. A
decision type without an encoding does not compile. Delivery stays with each
host: Copilot sends one step against the committed state and waits for a new
consult, simclient sends the whole selection and paces it through
`MatchFlowHarness`, which stamps the ids of the request being answered.

Snapshot consultation evaluates fidelity in the scope of the pending prompt.
Delivery validity and strategy confidence are separate: a relevant unsafe
import returns no response bytes, while an unrelated mismatch does not block a
prompt-complete constrained answer such as mulligan. A protocol-derived default
is eligible only when the supplied prompt contains the complete legal response
domain and the resulting decision validates against that domain.

Target decisions are grouped by GRE `targetIdx` and retain both group identity
and instance ids. Simclient flattens the complete desired map only at its
whole-selection submission boundary. Copilot diffs the grouped map against the
current committed prompt and emits one native response at a time.

Snapshot mode submits the advisor's desired `SimDecision` through simclient's
whole-decision submitter, with the messages Copilot encodes for the same
decision. Copilot's stepwise delivery is not exercised there. Snapshot shadow
compares desired decisions semantically, asks both sides again when they differ,
and records every repeatable difference with structured fidelity, unavailable,
import-finding, and agreement evidence per game.

`leyline.tooling.artifact` owns the neutral synthetic artifact lifecycle:
ConnectResp framing, GRE envelope serialization, canonical enum conversion,
timestamps, paired log/metadata naming, `source: simclient` provenance,
`runKind`, optional quarantine details, and ingestion. Simclient and acceptance
provide identity and message values without knowing file-shape mechanics.

Proof roles remain distinct:

- Forge AI is an upstream rules-engine solver or autonomous advisor.
- `MatchFlowHarness` executes deterministic YAML acceptance.
- The live client executes the same scripted intent through the Arena head.
- Copilot/Pilot measures autonomous robustness and native response delivery.
- Response helpers in `MatchFlowHarness` build messages by hand for scripted
  tests, as a check independent of the shared encoder.
- Conformance compares protocol fidelity.

## Consequences

Prompt-family behavior has one desired-response contract while host-specific
execution remains explicit. Grouped multi-target prompts cannot silently lose
their request-group identity. Unavailable Forge choices remain visible in
simclient stats and Copilot proposals instead of becoming silent defaults.

Acceptance can emit and ingest the same synthetic artifact shape without
depending on simclient package code. `summary.json` remains a minimal batch
verdict; detailed evidence stays in per-row stats and paired artifacts.

Each snapshot consultation creates and disposes one Forge place. Maintaining a
persistent reconstructed twin was rejected because it would add another mutable
state owner without improving the prompt-scoped decision contract.

## Alternatives Considered

- Add a generic `DecisionRealizer` that also delivers. Rejected because native
  incremental delivery and headless whole-selection submission have different
  ownership and would recreate a leaky abstraction. Encoding has no such split:
  one decision has one set of messages, so only that part is shared.
- Keep one encoding per host. Rejected after the two drifted: each host could
  answer prompts the other could not, and no simclient game sent the bytes a
  consult returns.
- Move retry suppression, land/cast/pass strategy, or telemetry into the advisor.
  Rejected because those are host concerns, not prompt decisions. Copilot's
  narrow main-phase safeguard remains in its host as an explicit fallback.
- Make the advisor depend on acceptance executors or run strategies. Rejected
  because the decision seam must serve both autonomous hosts and remain reusable
  by focused tests.
- Add a serialization framework or generalized artifact hierarchy. Rejected
  because the paired log/metadata lifecycle has one small, stable interface.

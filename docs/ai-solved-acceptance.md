---
summary: "Acceptance workflow for turning direct Forge-AI puzzle solutions into backend-neutral scripted suites."
read_when:
  - "a puzzle has a direct AI solution but fails through the GRE/headless path"
  - "writing acceptance YAML from a puzzle solution"
  - "classifying a headless-pass, native-client-fail acceptance result"
---
# AI-Solved Acceptance

AI-solved acceptance turns a rules-solvable puzzle into a deterministic scripted
acceptance contract.

Use it when the Forge-AI solver can find a line, but the same line must survive
the Leyline bridge and client-compatible action path.

## Proof ownership

- Forge AI is an upstream rules-engine solver. It establishes that the intended line is
  rules-solvable and may advise an autonomous run.
- `MatchFlowHarness` is the headless acceptance executor. It interprets the YAML
  intent deterministically and owns the acceptance verdict.
- Simclient is the synthetic discovery, fixed-seed reproduction, and
  policy-realization probe lane. Its logs and metadata are synthetic game
  output, not acceptance verdicts.
- The live client reuses the same YAML intent through the Arena head. Copilot and
  Pilot exercise autonomous robustness and native delivery.
- Conformance compares protocol fidelity against the appropriate evidence lane.

Do not use a Forge-AI or autonomous soak run as a substitute for deterministic
YAML acceptance.

Track generic policy-realization gaps separately from broad scout failures. The
workflow can start from a hand-authored puzzle, a rules-engine regression, or
any other direct-green/GRE-red mismatch; simclient scout compression is only one
entry path.

Scout findings usually enter this workflow only after a deck/seed failure is
compressed into a deterministic puzzle. Keep broad simclient failures in the
stats-first loop from `docs/simclient-iteration.md` until the direct Forge-AI
baseline is green and the GRE/headless path has a distinct mismatch.

Keep workflow/tooling friction separate from probe-specific policy bugs. That
backlog covers terminal live-proof batching, suite discovery, result checks,
prompt handoff after activation/modal choices, proof-video publishing,
smoke-scoped config overrides, and active-server checkout preflight.

## Loop

1. Write a focused `.pzl` with a deterministic board and one intended line.
2. Run it through the Forge-AI solver to prove the puzzle is rules-solvable.
3. Convert the compact solution facts into existing acceptance YAML under `data/puzzles/sets/*.yaml`.
4. Run `just test-acceptance`, or target one suite/scenario with the current
   `:engine:testAcceptance` Gradle properties.
5. Fix bridge, prompt, action, or engine behavior until the scripted suite is green.
6. When live proof is selected under [`AGENTS.md`](../AGENTS.md), reuse the same YAML through native-client acceptance and classify failures by layer.

The YAML is the contract. It stays backend-neutral: game intent only, no coordinates, delays, or UI gestures.

Targeted acceptance command:

```bash
./gradlew :engine:testAcceptance \
  -PacceptanceSuites=cost-selection-warmup \
  -PacceptanceScenarios=eaten-alive-sacrifice-lethal
```

Headless acceptance resolves card identity from the Forge-backed catalog.
Acceptance assertions describe semantic actions and gameplay outcomes; exact
client identities belong to conformance checks. Native execution still requires
a card available in that client's catalog.

Script each optional or numeric decision. Use `optional_action: { accept: true }`
or `optional_action: { accept: false }` for an optional action, and
`numeric_input: 2` for a numeric response. Use `numeric_input: 0` if the
intended payment is zero. Answer the opening-hand actions request before the
first turn with `opening_hand_actions: { take: [Leyline Axe] }`, naming the
cards whose actions to take; `take: []` declines them all. Headless acceptance fails if the harness would supply
one of these answers automatically or if one of these choices remains pending
when a scenario ends.

Card naming uses `name_card: Grizzly Bears`. The mandatory text request stays
pending until that semantic step answers it. The `card-name` suite covers found
and absent names in a finite library.

Modal responses accept
`modal_choice: { index: 0 }` for one mode or `modal_choice: { indices: [0, 1] }`
for multiple modes in one response.
Repeatable modes use duplicate indices, for example `modal_choice: { indices: [0, 0, 0] }`.

## One-Turn Win Fixtures

Default generated fixtures should be short and terminal:

```ini
[metadata]
Goal:Win
Turns:1
```

For one-turn automated runs, allow the engine to execute turn 1 by using a two-turn runtime cap, for example `--max-turns 2`.

Prefer terminal win fixtures when possible. `Goal:Win` gives the direct AI a strong objective, and the final result provides a sharper verdict than "some mechanic happened". The acceptance YAML can still assert the discriminating intermediate state instead of relying only on game end.

## YAML Shape

Use the existing loader schema only. Good generated YAML usually names:

- the action that must be available
- the cast, choice, target, cost payment, or attack sequence
- the smallest state assertions that prove the intended line happened

Example:

```yaml
- id: eaten-alive-sacrifice-lethal
  puzzle: eaten-alive-sacrifice-lethal
  run: cast Eaten Alive by sacrificing Ornithopter, exile Centaur Courser, then attack for lethal
  expect: Ornithopter is sacrificed, Grizzly Bears survives to attack, and the opponent loses
  steps:
    - expect:
        action: { type: cast, card: Eaten Alive }
    - cast: Eaten Alive
    - choose: { cto_id: 1 }
    - target: { side: opponent, zone: battlefield, card: Centaur Courser }
    - select_cost: { zone: battlefield, cards: [Ornithopter] }
    - resolve_stack: {}
    - expect:
        all:
          - zone_contains: { side: ours, zone: graveyard, card: Ornithopter }
          - zone_contains: { side: ours, zone: battlefield, card: Grizzly Bears }
          - zone_contains: { side: opponent, zone: exile, card: Centaur Courser }
    - pass_until:
        prompt: DeclareAttackersReq
        max_passes: 8
    - attack: { cards: [Grizzly Bears] }
    - pass_until:
        winner: ours
        loser: opponent
        max_passes: 8
```

If the YAML needs a concept the loader cannot express, add the smallest backend-neutral verb or condition to `engine/src/testSupport/kotlin/leyline/acceptance/` rather than inventing ad-hoc keys.

`attack.target` selects a battlefield permanent from the offered damage
recipients, including a controlled Siege protected by the opponent. Use
`{ side: ours, zone: battlefield, card: Invasion of Zendikar }` for that target.
The [Siege suite](../data/puzzles/sets/siege.yaml) exercises its defeat and
optional transformed cast through the normal combat and spell flows.

## Failure Classification

When direct AI passes but acceptance fails, classify the gap before fixing:

- **Puzzle/spec bug:** the direct line depended on state not encoded in the fixture, or the YAML asserts the wrong fact.
- **Bridge gap:** Forge state or callbacks do not project into the expected prompt/action shape.
- **Prompt/action adapter gap:** an available Forge decision is translated into the wrong GRE response.
- **Engine/client divergence:** headless state and native-client-visible state disagree.
- **Driver gap:** native-client acceptance cannot perform a backend-neutral YAML step yet.
- **Timing/flakiness:** the state is correct but the acceptance runner waits at the wrong boundary.

Fix the lowest layer that owns the mismatch. Do not paper over a bridge or adapter bug with extra YAML steps.

## Adapter Principle

The Forge-AI run is the decision baseline. The shared `PromptDecisionAdvisor`
returns a complete desired `SimDecision` for simclient and Copilot. Simclient
submits through its headless policy and fallback path; Copilot incrementally
realizes the same desired decision as native responses. Neither host moves its
run strategy into the advisor.

That baseline is only useful after direct Forge AI is green. Some legal puzzle
lines are direct-red because Forge AI's candidate selection or per-ability
heuristics decline the line before GRE is involved. In that case, do not infer a
bridge or adapter gap from GRE failure; keep the puzzle in solver triage
or adjust the fixture until direct AI takes the intended line.

Do not replace a missing adapter with a bespoke local policy. For example, if direct AI pays a sacrifice cost by choosing a specific Forge card, the GRE `PayCostsReq` handler should consult or recover that Forge-AI cost decision and map the chosen card to a PayCosts id. A heuristic such as "sacrifice the lowest board-value permanent" can make one puzzle green while hiding the actual parity gap.

Good fixes preserve this shape:

- direct AI chooses a Forge action/card/mode
- adapter maps that Forge entity to the current GRE prompt ids
- fallback greedy policy is used only when the Forge-AI consult is unavailable or unsafe
- training puzzles stay discriminating, so the wrong local heuristic still fails somewhere

## Policy Adapter Review Checklist

When reviewing a new Forge-AI policy adapter, check that it narrows a Forge decision to the exact client-domain response instead of approximating:

- **Exact action variant:** cast adapters must select the exact GRE action variant the Forge `SpellAbility` implies. For alternate costs, resolve the expected `alternativeGrpId` through `CastRails`; do not choose by boolean "has an alt cost".
- **Bounded prompt domain:** static-list, modal, and target adapters must restrict AI choices to the options present in the current GRE prompt. If the prompt only offers two colors, the AI consult must be constrained to those colors.
- **Stable id translation:** map Forge cards, players, modes, colors, and costs to the current prompt's ids. Avoid list positions unless the prompt contract defines positions as the id space.
- **Fail closed:** when exact mapping is unavailable or ambiguous, return no Forge-AI decision and let the existing fallback/skip path handle it. Do not guess the first legal option.
- **No probe-specific shortcuts:** no card-name, puzzle-name, or scenario-specific branches. A different card using the same prompt shape should benefit from the same adapter.
- **Winner-based verification:** for lethal probes, success means the expected `winnerSeat` / `loserSeat`, not merely `gameOver=true` or `failure=natural`.
- **Control coverage:** run the fixed red probe plus at least one nearby green control so the adapter does not regress an already-working prompt shape.

## Probe Design

A single puzzle can be solved accidentally by a local heuristic. Add repeated
fixtures only after the root adapter is fixed and the new case represents a
distinct decision boundary.

- Prefer one clear puzzle per failure class before adding same-class variants.
- Keep class probes discriminating: a wrong local fallback should flip `winnerSeat` / `loserSeat`.
- Keep expendable cards vanilla or triggerless unless the probe is specifically about triggered costs.
- Prefer `Goal:Win` and `Turns:1`; use `--max-turns 2` for one-turn direct/GRE runs.
- Allow longer fixtures only when the mechanic needs them, such as overload probes that need combat damage after the spell turn.
- Evaluate success by `winnerSeat=1` / `loserSeat`, not by `gameOver=true`.

---
summary: "Local control endpoints that propose, consult on, or realize a response for a pending prompt."
read_when:
  - "driving a seat from a script through the local control server"
  - "comparing a chosen decision with the Forge-AI proposal for the same prompt"
  - "changing CopilotProposalService or CopilotProposalRealizer"
---
# Copilot Endpoints

The local control server (`DebugServer`, loopback on `:8090` by default)
serves three read-only copilot endpoints. The proposal and realize endpoints
return a `CopilotProposal`. The consult endpoint returns
`{proposal, eval, fidelity, blind}`, with the `CopilotProposal` under
`proposal`, the position score under `eval`, and the snapshot report under
`fidelity`. None submits anything to the match.

When the consult cannot use the supplied board, because the board fails to
rebuild or verification finds a mismatch or a missing object the prompt
depends on (`fidelity.delivery` is `unavailable`), `proposal` is
`unrealizable` and `fidelity.unavailableReasons` names why. `blind` then carries a separate `CopilotProposal` built
from the prompt alone, or is null when the prompt allows no such answer. Its
`reason` starts with `blind:` and repeats why the board was unusable. A caller
that ignores `blind` sees the same unrealizable consult as before. A blind
answer is legal from the prompt alone and commits nothing beyond the decision
in front of the seat:

| Prompt | Blind answer |
| --- | --- |
| priority | pass |
| attackers | the prompt's `mustAttack` creatures one per step at the opponent, then submit once `canSubmitAttackers` allows it; none when requirements are reported without a named creature, a required creature cannot attack the opponent, or attacking costs mana |
| blockers | no blocks, unless blocks are required or already declared |
| mulligan | keep |
| order, damage assignment the engine prefilled in full, scry or surveil keeping every card on top | the prompt's own arrangement |
| distribution, effect-cost payment, selection or search with one legal answer | that answer |

Targets, mana payments, modes, casting-time options, numbers, names, optional
actions and replacement choices get no blind answer, because each choice there
commits to a strategy the prompt alone cannot justify. `responses` holds the encoded response
messages in delivery order. `promptKey`, `gameStateId` and `respId` identify
the prompt the proposal answers, so a caller can discard a stale result.

| Endpoint | Input | Decision |
| --- | --- | --- |
| `GET /api/copilot-proposal` | the active session seat's pending prompt | Forge AI |
| `POST /api/copilot-consult` | a supplied game state and prompt, optionally the consulting seat's deck list (`deckCards`, one grpId per copy) | Forge AI |
| `POST /api/copilot-realize` | the active session seat's pending prompt and a supplied decision | caller |

## Card names

A card-name prompt (`StringInputReq`) is answered with `intent: "card_name"`
and the name in `cardName`. The request does not say which names the effect
takes, so the consult reads that from the pending naming effect and checks
every name against it before answering. Alpine Moon, for example, only gets a
nonbasic land.

- Forge AI names the card. For some cards it looks at libraries and hands to
  do so, as it does in its own games. A live consult reads the real ones. In a
  board rebuilt from a snapshot, only the consulting seat's library is known, and
  only when `deckCards` is supplied. Every other library is filler, also where
  the snapshot shows a card in it. In the opponent's hand, cards the snapshot
  shows are kept and hidden ones are filler. Filler is taken out for this
  question, so those libraries look empty to Forge AI, and it sees only the shown
  cards of that hand. A real Mountain in a library or in that hand is taken out
  with it.
- When Forge AI has no name the effect accepts, the first accepted name from a
  short fixed list is used, and `reason` starts with `unconsidered:`.
- When what the effect accepts cannot be read, a fixed name is offered unchecked on
  a fresh prompt, with a `reason` that says so. A prompt that already reports
  a rejected name is then `unrealizable`.

`card_name` has no supplied form.

## Discards

A discard request (`SelectNReq` with the discard context) with no minimum may
be left empty, but what empty means depends on what asked for it.

- A cost, such as Psychic Frog's or Twinned Vision's flashback: empty backs
  out of the cost. The consult names as many cards as the cost needs, chosen by
  Forge AI.
- An "unless", echo or cumulative upkeep cost, such as Painful Quandary's:
  Forge AI is first asked whether it would pay. A rebuilt board does not hold
  the spell a counter effect is about, so there Forge AI is not asked. A cost
  the player already picked from several options is paid.
- An effect that lets the player discard fewer, such as Rites of Spring: Forge
  AI picks between none and all.

When Forge AI chooses no card, `targets` is empty and `reason` starts with
`declined:`. When a selection is left empty without asking Forge AI, `reason`
starts with `unconsidered:`. That is also the answer when several parts of the
card could have asked for the discard.

## `POST /api/copilot-realize`

The body is a `SuppliedDecision`: an `intent` plus the fields that intent
needs. Field names follow the proposal, but every id is a bare instance id
where the proposal reports an `EntityRef`. Fields outside `SuppliedDecision`,
such as `promptKey` or `responses`, are rejected, so a proposal cannot be
posted back as is. Supplied and Forge-AI decisions go through the same
`CopilotProposalRealizer` and the same iterative steps. Equal decisions
produce equal responses. Scripted drivers and deterministic realizer tests
use it to encode a step they have already chosen.

```json
{"intent": "cast", "card": 312}
{"intent": "target", "targets": [318]}
{"intent": "attack", "targets": [305], "attackRecipients": [{"attackerId": 305, "recipientId": 4}]}
{"intent": "block", "blocks": [{"blocker": 305, "attacker": 318}]}
```

| Intent | Fields |
| --- | --- |
| `play_land`, `cast`, `cast_mdfc`, `cast_adventure`, `cast_omen`, `activate`, `perform` | `card`, optional `abilityGrpId` / `alternativeGrpId` to pick one offered action, optional `holdPriority: true` to keep priority after it |
| `perform` on a mana payment | `card` of an offered payment action. When the card can both help and make mana, `card` alone chooses its helper action; supply `abilityGrpId` for the exact mana ability. |
| `pass`, `cancel`, `keep_hand`, `choose_starting_player` | none |
| `target` | `targetGroups` keyed by `targetIdx`, or `targets` for a single target group |
| `attack` | `targets` (attacker ids), optional `attackRecipients` (one offered defender per listed attacker) |
| `block` | `blocks`; empty means no blockers |
| `submit_targets`, `submit_attackers`, `submit_blockers` | none |
| `select_n`, `pay_cost`, `search`, `order` | `targets` |
| `modal` | `ctoId`, `modalGrpIds` |
| `mana_type` | `manaTypes` |
| `numeric` | `numericValue`, plus `ctoId` for a casting-time X |
| `optional_cost` | `ctoId` of an optional-cost row, answered with that row's type (`0` declines with `Done`) |
| `alternate_cost` | `ctoId` of a `ChooseOrCost` row, `targets` with the one offered branch id (an `alternate_cost` proposal reports it in `responseIds`) |
| `optional_action` | `accept` |
| `auto_tap` | `ctoId` as the solution index |
| `distribute` | `distribution`; empty (no rows) is accepted when the prompt's per-target minimum is `0` (a prevention shield), otherwise reported missing |
| `select_replacement` | `replacementEffectId` of an offered row |

Each intent answers only its own prompt types; `cancel` answers any prompt.
Actions, payment actions and replacement rows come verbatim from the
pending prompt. A mana payment answered with `perform` pays one part of the
cost, and the server sends a new `PayCostsReq` for the rest; answer it with
another `perform`, or with `pass` to finish paying, as the client's Done
button does. `auto_tap` needs a solution the prompt offers. For
target and combat declarations, the result is the next step toward the
supplied set, the same diff the AI path uses. Repeat the call after each
re-prompt until it returns the submit step. Unlike the AI path, the supplied
path refuses target groups, targets, attackers and blocks the prompt does
not offer instead of dropping them. A block plan that differs from the
committed blocks first takes back what it leaves out, one block per step,
then declares what is missing; an empty plan takes back all of them. Blocks
the prompt requires stay. While the prompt warns about the declared blocks,
the same plan does not realize: supply another one.

A [proposal](../engine/src/main/kotlin/leyline/copilot/CopilotProposal.kt)
reports the full intended declaration in `combatPlan` when known. It maps
attacker to defender (null for the implicit duel opponent) or blocker to
attacker. An empty map means no creatures. A missing plan means the intent
is unknown. For advice, `decisionSource` identifies the policy that chose
the answer (`ForgeAi`, `CopilotSafeguard` or `Default`). Supplied decisions
have no source.

An attack proposal reports only the next step in `attackRecipients`.
Use the full plan to supply a multi-attacker declaration. Each `recipientId` is a player seat
or a permanent instance id offered for that attacker. If several opponents
can be attacked, specify which one. In a duel, omitting the pair still
chooses the opposing player when available. Supply a planeswalker's
instance id to attack it instead. Once the prompt echoes an attack, omit
its pair or repeat the same defender. A different defender for that
attacker makes the supplied plan `unrealizable` before the next step.

The endpoint holds the session lock and realizes only while the prompt is
outstanding, the same check `MatchSession.copilotProposal` applies. A prompt that has been answered or replaced
returns `unrealizable` with a `stale prompt` reason.

A decision the vocabulary cannot express returns `intent: "unrealizable"`
with no responses and a `reason` naming what is missing, for example a
missing field, a prompt type the intent does not answer, an action the
prompt does not offer, both `targets` and `targetGroups`, a repeated
distribution instance, an `optional_cost` row that is not an optional
cost, or an intent with no supplied form (`group`, `assign_damage`,
`card_name`, `mulligan`, `gather_counters`, `select_counters`). A body that does not parse as
a `SuppliedDecision` returns `400`.

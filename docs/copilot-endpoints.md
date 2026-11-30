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
return a `CopilotProposal`. The consult endpoint returns `{proposal, eval}`,
with the `CopilotProposal` under `proposal` and the position score under
`eval`. None submits anything to the match. `responses` holds the encoded response
messages in delivery order. `promptKey`, `gameStateId` and `respId` identify
the prompt the proposal answers, so a caller can discard a stale result.

| Endpoint | Input | Decision |
| --- | --- | --- |
| `GET /api/copilot-proposal` | the active session seat's pending prompt | Forge AI |
| `POST /api/copilot-consult` | a supplied game state and prompt | Forge AI |
| `POST /api/copilot-realize` | the active session seat's pending prompt and a supplied decision | caller |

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
{"intent": "block", "blocks": [{"blocker": 305, "attacker": 318}]}
```

| Intent | Fields |
| --- | --- |
| `play_land`, `cast`, `cast_mdfc`, `cast_adventure`, `cast_omen`, `activate`, `perform` | `card`, optional `abilityGrpId` / `alternativeGrpId` to pick one offered action |
| `pass`, `cancel`, `keep_hand`, `choose_starting_player` | none |
| `target` | `targetGroups` keyed by `targetIdx`, or `targets` for a single target group |
| `attack` | `targets` (attacker ids) |
| `block` | `blocks`; empty means no blockers |
| `submit_targets`, `submit_attackers`, `submit_blockers` | none |
| `select_n`, `pay_cost`, `search`, `order` | `targets` |
| `modal` | `ctoId`, `modalGrpIds` |
| `mana_type` | `manaTypes` |
| `numeric` | `numericValue`, plus `ctoId` for a casting-time X |
| `optional_cost` | `ctoId` (`0` finishes) |
| `optional_action` | `accept` |
| `auto_tap` | `ctoId` as the solution index |
| `distribute` | `distribution` |
| `select_replacement` | `replacementEffectId` of an offered row |

Each intent answers only its own prompt types; `cancel` answers any prompt.
Actions and replacement rows come verbatim from the pending prompt. For
target and combat declarations, the result is the next step toward the
supplied set, the same diff the AI path uses. Repeat the call after each
re-prompt until it returns the submit step. Unlike the AI path, the supplied
path refuses target groups, targets, attackers and blocks the prompt does
not offer instead of dropping them. A block plan is declared once: on the
re-prompt that carries committed blocks, only the same plan realizes, as
the submit step.

The endpoint holds the session lock and realizes only while the prompt is
outstanding, the same check `MatchSession.copilotProposal` applies. A prompt that has been answered or replaced
returns `unrealizable` with a `stale prompt` reason.

A decision the vocabulary cannot express returns `intent: "unrealizable"`
with no responses and a `reason` naming what is missing, for example a
missing field, a prompt type the intent does not answer, an action the
prompt does not offer, both `targets` and `targetGroups`, a repeated
distribution instance, or an intent with no supplied form (`alternate_cost`, `group`, `assign_damage`, `card_name`,
`mulligan`). A body that does not parse as a `SuppliedDecision` returns `400`.

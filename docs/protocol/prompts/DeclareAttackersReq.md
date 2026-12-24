---
summary: "DeclareAttackersReq: iterative attack declaration; attacker rows, damage recipients, attack alternatives, delta responses, echo and submission."
entity: prompt/DeclareAttackersReq
---
# DeclareAttackersReq

`DeclareAttackersReq` asks the deciding player which creatures the active
player attacks with and what each attacks (CR 508.1). The deciding player is
normally the active player. Declaration is an exchange: each
`DeclareAttackersResp` changes the declaration, the server answers with a
fresh request showing it, and `SubmitAttackersReq` commits it. The exchange
has the same form as [SelectTargetsReq](SelectTargetsReq.md) and
`DeclareBlockersReq`.

Enum values below are written without their type prefix: `Player` is
`DamageRecType_Player`.

## Request

| Field | Role |
|---|---|
| `systemSeatIds` | The deciding seat, also named by `turnInfo.decisionPlayer`. In every observed game it is the active player. |
| `msgId` | Echoed as `respId` by `DeclareAttackersResp` and `SubmitAttackersReq`. |
| `gameStateId` | The GSM the declaration belongs to. Each echo has a new one. |
| `prompt` | `promptId=6`, with no parameters. |
| `allowCancel`, `allowUndo` | Absent. |

| `declareAttackersReq` field | Role |
|---|---|
| `attackers` | One row per way a creature can attack, with the current selection. |
| `qualifiedAttackers` | The same rows without selections: what may legally attack. |
| `canSubmitAttackers` | Whether the current declaration may be submitted. |
| `hasRestrictions` | Present when attack restrictions apply. |
| `hasRequirements` | Present when attack requirements apply, such as a creature that attacks each combat if able. |
| `AttackWarnings` | One entry per unmet requirement: `instanceId` names the creature, `type` is `MustAttack`, and `warningPromptId` names the warning text. |
| `manaCost` | The cost of the attack as declared so far; see [Attack costs](#attack-costs). With nothing to pay it holds one empty entry. |

| Attacker row field | Role |
|---|---|
| `attackerInstanceId` | The creature. |
| `legalDamageRecipients` | What it may attack: a player (`Player`, `playerSystemSeatId`) or a planeswalker (`PlanesWalker`, `planeswalkerInstanceId`). |
| `selectedDamageRecipient` | Present when the creature is declared, naming what it attacks. |
| `alternativeGrpId` | The attack alternative this row offers, such as `261` for Enlist. Absent on the ordinary attack row. |
| `mustAttack` | Present on the row of a creature that is required to attack (CR 508.1d). |

## Attack requirements

This section covers creatures that attack each combat if able and have no
attack cost. When such a creature exists and nothing is declared yet,
`attackers` holds only the rows of the creatures that must attack, each with
`mustAttack`; `qualifiedAttackers` still lists every creature that may
attack, and `canSubmitAttackers` is absent. The client declares the required
creatures, one row at a time or with `autoDeclare`, before anything else.
Once every required creature is declared, the echo lists a row for every
qualified creature, keeps `mustAttack` on the required ones and carries
`canSubmitAttackers=true`. A `SubmitAttackersReq` sent while a requirement
can still be met is refused with an `IllegalRequest` whose reason is
`FailureReason_UnexpectedMessage`, and the server sends the same request
again with a new `gameStateId`.

## Attack costs

This section covers one permanent that makes the attacking player pay generic
mana for each creature attacking its controller, such as Ghostly Prison
(CR 508.1h). While no creature is declared, `manaCost` holds one empty entry,
as with no tax. After a declaration it holds one entry with the total for all
declared creatures: `count` is the sum, `objectId` is the taxing permanent and
`abilityGrpId` its ability.

`SubmitAttackersReq` does not pay the cost. The server sends a GSM that
already shows the declared creatures tapped and attacking, and in the same
batch one [PayCostsReq](PayCostsReq.md#attack-cost) for the whole amount.
Once it is paid, the next GSM carries the payment and combat goes on.

If the player cancels, the attack is taken back: a full GSM with
`update=GameStateUpdate_Undo` shows the creatures untapped and still
declared, and a fresh `DeclareAttackersReq` offers the same declaration, with
its selections and `manaCost`. The player can then change it or submit it
again.

## Attack alternatives

A creature that can attack in more than one way, such as a creature with
Enlist (CR 702.154), appears once per way: an ordinary row without
`alternativeGrpId` and a row with the alternative's ability ID. The
alternative belongs to the row, not to the recipient or the card. Once one of
the rows is selected, the request carries only that row for the creature.

## Candidate identity

`attackerInstanceId` is the creature's instance ID. A recipient is a seat ID
for a player or an instance ID for a planeswalker; its `type` says which.
When a creature has several rows, the row is identified by
`attackerInstanceId` together with `alternativeGrpId`.

## Response

`DeclareAttackersResp` changes the declaration:

| Field | Role |
|---|---|
| `gameStateId`, `respId` | The current request's `gameStateId` and `msgId`. |
| `declareAttackersResp.selectedAttackers` | Rows to change, normally one. A row with `selectedDamageRecipient` declares the creature or changes what it attacks; a row without it removes an already declared creature. The client may copy `legalDamageRecipients` and `alternativeGrpId` from the request. |
| `declareAttackersResp.autoDeclare`, `autoDeclareDamageRecipient` | Declare every creature that can attack, attacking the given recipient. |

`SubmitAttackersReq` commits the current declaration. It has no payload
beyond `gameStateId` and `respId`, which name the newest request. Submitting
with no creature declared declares no attack when that is legal under the
attack requirements (CR 508.1d). A player may decline to pay an optional
cost to attack, so an attack requirement does not always rule it out.

## Lifecycle

1. A GSM opens the declare-attackers step.
2. `DeclareAttackersReq` follows in the same batch, with that GSM's
   `gameStateId`.
3. The client sends `DeclareAttackersResp`.
4. The server publishes a new GSM and a fresh `DeclareAttackersReq` with that
   GSM's `gameStateId`, showing the whole declaration.
5. Steps 3 and 4 repeat until the client sends `SubmitAttackersReq` for the
   newest request.
6. The next GSMs commit the declaration and continue: attack triggers, an
   attack cost to pay, or priority in the declare-attackers step. The server
   can send an empty `SubmitAttackersResp` first.

## Contract

The response rule shared by every request applies here:
[Messages.resp-correlates](../stream/messages.md#Messages.resp-correlates).

- <a id="DeclareAttackersReq.follows-state"></a>**DeclareAttackersReq.follows-state.**
  The request `MUST` follow, in the same message batch, a GSM with the same
  `gameStateId`.
- <a id="DeclareAttackersReq.prompt"></a>**DeclareAttackersReq.prompt.** The
  outer prompt `MUST` be `promptId=6` with no parameters, and `allowCancel`
  `MUST` be absent.
- <a id="DeclareAttackersReq.recipients"></a>**DeclareAttackersReq.recipients.**
  Every attacker row `MUST` carry at least one `legalDamageRecipients` entry.
  A `Player` recipient `MUST` carry `playerSystemSeatId`, and a `PlanesWalker`
  recipient `MUST` carry `planeswalkerInstanceId`.
- <a id="DeclareAttackersReq.qualified"></a>**DeclareAttackersReq.qualified.**
  A row of `qualifiedAttackers` `MUST NOT` carry `selectedDamageRecipient`.
- <a id="DeclareAttackersReq.selected-single-row"></a>**DeclareAttackersReq.selected-single-row.**
  A declared creature `MUST` appear in exactly one row of `attackers`: the
  selected row, with `selectedDamageRecipient`.
- <a id="DeclareAttackersReq.alternative-rows"></a>**DeclareAttackersReq.alternative-rows.**
  *(provisional)* Grounded for Enlist: an undeclared creature that can attack
  with an alternative `MUST` have one row without `alternativeGrpId` and one
  row with `alternativeGrpId=261`.
- <a id="DeclareAttackersReq.must-attack-rows"></a>**DeclareAttackersReq.must-attack-rows.**
  *(provisional)* Grounded for creatures that attack each combat if able,
  with no attack cost: before any creature is declared, `attackers` `MUST`
  hold exactly the rows of the creatures that must attack, each with
  `mustAttack=true`.
- <a id="DeclareAttackersReq.must-attack-submit"></a>**DeclareAttackersReq.must-attack-submit.**
  *(provisional)* Same scope: the server `MUST` refuse a `SubmitAttackersReq`
  whose declaration leaves out a creature that must attack, answering
  `IllegalRequest` with `FailureReason_UnexpectedMessage` and a fresh
  `DeclareAttackersReq`.
- <a id="DeclareAttackersReq.empty-mana-cost"></a>**DeclareAttackersReq.empty-mana-cost.**
  *(provisional)* With no attack cost, or with no creature declared,
  `manaCost` `MUST` hold exactly one empty entry.
- <a id="DeclareAttackersReq.total-mana-cost"></a>**DeclareAttackersReq.total-mana-cost.**
  *(provisional)* Grounded for one permanent that taxes each attacker with
  generic mana: once creatures are declared, `manaCost` `MUST` hold one entry
  with the total for all of them, whose `objectId` is the taxing permanent
  and whose `abilityGrpId` is its taxing ability.
- <a id="DeclareAttackersReq.cost-once"></a>**DeclareAttackersReq.cost-once.**
  *(provisional)* Same scope: after accepting the `SubmitAttackersReq`, the
  server `MUST` ask for that total with one `PayCostsReq`, not one per
  creature.
- <a id="DeclareAttackersReq.cost-declined"></a>**DeclareAttackersReq.cost-declined.**
  *(provisional)* Same scope: when the player cancels that payment, the
  server `MUST` send a GSM in which the declared creatures are untapped
  again, followed by a new `DeclareAttackersReq` with the same creatures
  selected.
- <a id="DeclareAttackersReq.resp-select"></a>**DeclareAttackersReq.resp-select.**
  The server `MUST` treat a `selectedAttackers` row with
  `selectedDamageRecipient` as declaring that creature against that
  recipient, and a row without it as removing that creature from the
  declaration.
- <a id="DeclareAttackersReq.resp-auto"></a>**DeclareAttackersReq.resp-auto.**
  The server `MUST` treat `autoDeclare=true` as declaring every creature with
  an ordinary attack row against `autoDeclareDamageRecipient`.
- <a id="DeclareAttackersReq.echo"></a>**DeclareAttackersReq.echo.** After
  applying a `DeclareAttackersResp`, the server `MUST` publish a new GSM and
  then a new `DeclareAttackersReq` with that GSM's `gameStateId`, in which
  each declared creature's row carries its `selectedDamageRecipient`.
- <a id="DeclareAttackersReq.submit-commits"></a>**DeclareAttackersReq.submit-commits.**
  The server `MUST NOT` commit attackers before it accepts a
  `SubmitAttackersReq` for the newest request. When declaring no attackers
  is legal under the attack requirements (CR 508.1d), it `MUST` accept one
  with no declared creature as declaring no attack.

## Open points

- Which `alternativeGrpId` values exist besides Enlist's `261`, for example
  for Exert, and do they share Enlist's row layout?
- When is `canSubmitAttackers` false, and what does the client do then?
- With several taxing permanents, or a tax that is not generic mana, does
  `manaCost` hold one entry for each?
- What does the server do with a submitted attack whose cost the player
  cannot pay?
- Besides the attack-requirement case above, when does `qualifiedAttackers`
  list a creature that `attackers` does not?
- How do requirements that name a player or planeswalker to attack, and
  requirements with an optional attack cost, show in the request?
- With several creatures that must attack, what does the echo carry after
  only some of them are declared?
- Can a battle be a damage recipient, and with which `DamageRecType`?
- When another player controls the active player's turn (CR 723), is the
  request sent to that player's seat?

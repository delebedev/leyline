---
summary: "AssignDamageReq: divide an attacker's combat damage among its blockers and, with trample, the defending player, or assign it as though the attacker weren't blocked; assigner rows, slots, AssignDamageResp and lifecycle."
entity: prompt/AssignDamageReq
---
# AssignDamageReq

`AssignDamageReq` asks the attacking player how an attacking creature divides
its combat damage among the creatures blocking it and, when it has trample,
the player it attacks (CR 510.1c–d). The request carries a proposed division;
the answer returns the division the player chose. For an attacker that may
assign its combat damage as though it weren't blocked, the same request also
carries that choice; see [As though unblocked](#as-though-unblocked).

## Request

| Field | Role |
|---|---|
| `systemSeatIds` | The attacking player. |
| `msgId` | Echoed by the response as `respId`. |
| `gameStateId` | The GSM the division is made against. |
| `prompt`, `allowCancel` | Absent. Each assigner carries its own prompt. |

| `damageAssigners` row field | Role |
|---|---|
| `instanceId` | The attacking creature. |
| `totalDamage` | The combat damage it assigns. |
| `assignments` | One slot per recipient; see below. |
| `decisionPrompt` | `promptId=8` with one `CardId` parameter naming the attacker; `promptId=127` when `canIgnoreBlockers` is set. |
| `canIgnoreBlockers` | Set when the attacker may assign its combat damage as though it weren't blocked; not set on ordinary or trample assigners. |

| Slot field | Role |
|---|---|
| `instanceId` | A blocking creature, the seat ID of the defending player, or, with `canIgnoreBlockers`, the permanent the attacker attacks. |
| `minDamage` | On a blocker: the damage that counts as lethal for it, even when that exceeds `totalDamage`. |
| `maxDamage` | On the player: the most damage it can receive, which is `totalDamage` minus the blockers' `minDamage` when that is positive. |
| `assignedDamage` | The proposed damage for this recipient. Absent means `0`. |

One request carries one assigner. Without `canIgnoreBlockers`, a player slot
follows the blocker slots when the attacker has trample. The proposal assigns lethal damage to the
blocker slots in order until the damage runs out, and any damage left over to
the last slot: the player with trample, otherwise the last blocker. A blocker
whose lethal damage exceeds what is left keeps its full `minDamage` and is
proposed only what is left: a 7-power attacker blocked by a 12/12 proposes
`minDamage` `12`, `assignedDamage` `7`.

## As though unblocked

A blocked attacker that may assign its combat damage as though it weren't
blocked (Thorn Elemental, or any attacker under Siege Behemoth) is asked
through its damage request; no separate yes-or-no request comes first. The
assigner sets `canIgnoreBlockers`, its `decisionPrompt` is `promptId=127`
with the attacker's `CardId`, and after the blocker slots it carries one slot
for what the attacker attacks: the defending player by seat ID, or the
attacked permanent by instance ID. That slot's `maxDamage` is `totalDamage`;
its proposed damage is `0`, or the excess with trample. The request is sent
for a lone blocker too, and for an attacker that is still blocked but whose
blockers have all left combat: that request carries only the attacked slot.

A response with all of `totalDamage` on that slot and `0` on every blocker
assigns the damage as though the attacker weren't blocked. A response with
damage on the blockers is the ordinary division; with trample, the excess may
go to that slot as usual. While blockers remain, the proposal is the ordinary
division, so an answer that echoes it declines. With no blockers left and no
trample, the proposal is `0` on the slot, and a response with `0` (or an echo)
declines: the attacker assigns no combat damage (CR 506.4, 510.1c). With
trample and no blockers left, the proposal is all of `totalDamage` on the
slot, so an echo counts as yes; the attacker deals all of it there either way
(CR 702.19e). Known gap: when the attacker tramples over planeswalkers and
attacks a planeswalker, Forge deals that yes to the planeswalker's controller
instead.

The Arena client asks the question with the attacker's name ("Assign damage
as though Thorn Elemental weren't blocked?") and No and Yes buttons. Yes
answers at once with all of `totalDamage` on the attacked slot and no
`assignedDamage` on the blocker slots. No opens the
client's own damage division among the blockers; its Done answers with that
division and no `assignedDamage` on the attacked slot. Both answers echo
`instanceId`, `totalDamage`, `canIgnoreBlockers` and each slot's
`minDamage`, and give every slot `maxDamage` equal to `totalDamage`. For
example, a 7-power Thorn Elemental blocked by a 12/12, attacking the player
in seat 2:

| Answer | Blocker slot | Slot `2` |
|---|---|---|
| Yes | `minDamage` `12`, `maxDamage` `7` | `maxDamage` `7`, `assignedDamage` `7` |
| No, then Done | `minDamage` `12`, `maxDamage` `7`, `assignedDamage` `7` | `maxDamage` `7` |

Not seen in a real game: the attacked planeswalker or battle as that slot,
an attacker with trample, several blockers, and the request with no blockers
left. The client prompt table gives `127` as assigning damage for a card that
can assign it as though it weren't blocked, and the client's own data accepts
a division only when damage lands only on the blockers or only on the
attacked slot.

## Candidate identity

Blocker slots name creatures by instance ID. A player slot names the defending
player by seat ID, never the deciding seat.

## Response

The client answers with `ClientMessageType_AssignDamageResp`, correlated as in
[the message stream](../stream/messages.md#Messages.resp-correlates).

| Field | Role |
|---|---|
| `assignDamageResp.assigners` | One row per request assigner, with its `instanceId`, `totalDamage` and the same slots in the same order, each with its chosen `assignedDamage`. A slot without `assignedDamage` is assigned `0`. The client echoes `canIgnoreBlockers` and the slots' `minDamage`, and may add `maxDamage` to blocker slots. |

## Lifecycle

1. Blockers are committed and the combat damage step begins.
2. `AssignDamageReq` follows a GSM, as in
   [the message stream](../stream/messages.md), for each attacker whose
   division is a choice or that may assign as though it weren't blocked.
3. The client answers.
4. The next GSMs deal combat damage or ask about the next attacker.

## Contract

- <a id="AssignDamageReq.single-assigner"></a>**AssignDamageReq.single-assigner.**
  A request `MUST` carry exactly one `damageAssigners` row, whose
  `decisionPrompt` is `promptId=8`, or `127` when `canIgnoreBlockers` is
  set, with a `CardId` parameter equal to the row's `instanceId`.
- <a id="AssignDamageReq.blocker-slots"></a>**AssignDamageReq.blocker-slots.**
  Every blocking creature of the attacker `MUST` have one slot carrying its
  lethal damage in `minDamage`.
- <a id="AssignDamageReq.trample-slot"></a>**AssignDamageReq.trample-slot.**
  When `canIgnoreBlockers` is not set, the attacker has trample and its `totalDamage` exceeds the sum of the
  blockers' `minDamage`, the request `MUST` include a slot for the defending
  player, named by seat ID, whose `maxDamage` is `totalDamage` minus that
  sum.
- <a id="AssignDamageReq.ignore-blockers"></a>**AssignDamageReq.ignore-blockers.**
  When `canIgnoreBlockers` is set, the request `MUST` include a slot for the
  player or permanent the attacker attacks whose `maxDamage` is
  `totalDamage`, and a response with all of `totalDamage` on that slot
  `MUST` assign the damage as though the attacker weren't blocked.
- <a id="AssignDamageReq.ignore-blockers-slot"></a>**AssignDamageReq.ignore-blockers-slot.**
  When `canIgnoreBlockers` is set, the request `MUST` carry exactly one slot
  after the blocker slots, and none other: the defending player by seat ID,
  or the attacked planeswalker or battle by instance ID, with `maxDamage`
  equal to `totalDamage`, also with trample. The planeswalker or battle slot
  and the trample case are not seen in a real game.
- <a id="AssignDamageReq.proposal-total"></a>**AssignDamageReq.proposal-total.**
  The proposed `assignedDamage` values of an assigner `MUST` add up to its
  `totalDamage`, except when `canIgnoreBlockers` is set, no blocker is left
  and the attacker has no trample: then the proposal, and a declining
  response, assign `0`.
- <a id="AssignDamageReq.resp-slots"></a>**AssignDamageReq.resp-slots.** The
  server `MUST NOT` apply a response whose assigners or slots differ from the
  request's, or that assigns a negative amount. It `MUST` read a slot
  without `assignedDamage` as assigning `0`.

## Open points

- When a trampling attacker's `totalDamage` does not exceed the sum of the
  blockers' `minDamage`, does the player slot carry `maxDamage` `0`, omit the
  field, or not appear?

- How does the choice in [As though unblocked](#as-though-unblocked) combine
  with trample, with an attacked planeswalker or battle, with several blockers
  and with no blockers left?
- How does the server answer a response it cannot apply? Is
  `FailureReason_InvalidDamageAssignment` the `IllegalRequest` reason?
- When is the division asked rather than made by the server, and what is
  `AssignDamageConfirmation` for?
- How are several attackers, or one creature blocking several attackers,
  handled?

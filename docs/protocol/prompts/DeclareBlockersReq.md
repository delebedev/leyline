---
summary: "DeclareBlockersReq: iterative block declaration; blocker rows, block warnings and requirements, delta responses merged into the accumulated declaration, echo and submission."
entity: prompt/DeclareBlockersReq
---
# DeclareBlockersReq

`DeclareBlockersReq` asks the defending player which creatures block and
which attacker each blocks (CR 509.1). Declaration is an exchange: each
`DeclareBlockersResp` changes some blockers, the server answers with a fresh
request showing the whole declaration, and `SubmitBlockersReq` commits it.
It has the form of [DeclareAttackersReq](DeclareAttackersReq.md), with a
blocker-to-attacker map as the accumulated state.

## Request

| Field | Role |
|---|---|
| `systemSeatIds` | The defending player. |
| `msgId` | Echoed as `respId` by `DeclareBlockersResp` and `SubmitBlockersReq`. |
| `gameStateId` | The GSM the declaration belongs to. Each echo has a new one. |
| `prompt` | `promptId=7`, with no parameters. |
| `allowCancel`, `allowUndo` | Absent. |

| `declareBlockersReq` field | Role |
|---|---|
| `blockers` | One row per creature that can block. |
| `hasRestrictions` | Present when blocking restrictions apply, such as an attacker that can't be blocked except by two or more creatures. |
| `hasRequirements` | Present when blocking requirements apply, such as an attacker that must be blocked if able. |
| `blockWarnings` | Problems with the current declaration, each naming an attacker (`instanceId`), a `type` such as `BlockWarningType_InsufficientBlockers` or `BlockWarningType_MustBeBlocked`, and a `warningPromptId` such as `117` or `121`. |
| `manaCost` | The cost of the declared blocks. With no blocking cost it holds one empty entry. |

| Blocker row field | Role |
|---|---|
| `blockerInstanceId` | The creature. |
| `attackerInstanceIds` | The legal attackers it does not block yet, while it may block more: every legal attacker on an unassigned row, none once it blocks `maxAttackers` attackers. |
| `selectedAttackerInstanceIds` | On an assigned row: the attackers it blocks. |
| `maxAttackers` | How many attackers it may block: `1` for ordinary creatures, one more for each additional creature it can block, and the number of attackers it can legally block when it can block any number of creatures. |
| `mustBlock` | Present when the creature is required to block (CR 509.1c). |

## Block requirements

This section covers an attacker that must be blocked if able, whether the
requirement comes from the attacker or from an effect that makes one
creature block it, with no blocking cost. While no creature blocks that
attacker, `hasRequirements` is set, every row that can block it carries
`mustBlock`, and `blockWarnings` holds a `BlockWarningType_MustBeBlocked`
entry with `warningPromptId=121` naming the attacker. The client declares
one of those creatures against it. The echo keeps `mustBlock` on the
declared row, clears it from the other rows, and carries no warning for the
attacker. A `SubmitBlockersReq` sent while the requirement can still be met
is refused with an `IllegalRequest` whose reason is
`FailureReason_UnexpectedMessage`, and the server sends the same request
again with a new `gameStateId`.

## Candidate identity

Blockers and attackers are both creature instance IDs. A row is identified by
`blockerInstanceId`; the attackers it names are identified by their own
instance IDs.

## Response

`DeclareBlockersResp` changes the declaration:

| Field | Role |
|---|---|
| `gameStateId`, `respId` | The current request's `gameStateId` and `msgId`. |
| `declareBlockersResp.selectedBlockers` | Rows to change. A row with `selectedAttackerInstanceIds` assigns that blocker; a row without it, or with an empty list, removes its assignment. The client may copy other fields from the request row. |

A row's `selectedAttackerInstanceIds` names the blocker's whole selection.
For a blocker that may block several attackers, a row naming a single
attacker it does not block yet adds that attacker while it blocks fewer than
`maxAttackers`; a blocker with `maxAttackers=1` is reassigned instead.

The response is a delta. It can carry one row or several, and blockers it does
not mention keep their current assignment.

`SubmitBlockersReq` commits the current declaration. It has no payload beyond
`gameStateId` and `respId`, which name the newest request. Submitting with no
assigned blocker declares no blocks when that is legal under the blocking
requirements (CR 509.1c). A player may decline to pay an optional cost to
block, so a blocking requirement does not always rule it out.

## Lifecycle

1. A GSM opens the declare-blockers step.
2. `DeclareBlockersReq` follows in the same batch, as in
   [the message stream](../stream/messages.md).
3. The client sends `DeclareBlockersResp`.
4. The server merges it into the declaration and publishes a new GSM and a
   fresh `DeclareBlockersReq` with that GSM's `gameStateId`, showing the whole
   declaration and any `blockWarnings` it raises.
5. Steps 3 and 4 repeat until the client sends `SubmitBlockersReq` for the
   newest request.
6. The next GSMs commit the blocks and continue to blocker ordering, triggers
   or priority. The server can send an empty `SubmitBlockersResp` first.

## Contract

- <a id="DeclareBlockersReq.prompt"></a>**DeclareBlockersReq.prompt.** The
  outer prompt `MUST` be `promptId=7` with no parameters, and `allowCancel`
  `MUST` be absent.
- <a id="DeclareBlockersReq.row-shape"></a>**DeclareBlockersReq.row-shape.**
  An unassigned blocker row `MUST` carry `attackerInstanceIds` and no
  `selectedAttackerInstanceIds`. An assigned row `MUST` carry
  `selectedAttackerInstanceIds`; it `MUST` carry no `attackerInstanceIds`
  once it blocks `maxAttackers` attackers, and until then it lists the legal
  attackers it does not block yet.
- <a id="DeclareBlockersReq.max-attackers"></a>**DeclareBlockersReq.max-attackers.**
  Every blocker row `MUST` carry `maxAttackers`, and the server `MUST NOT`
  accept a declaration in which a blocker blocks more attackers than that.
- <a id="DeclareBlockersReq.empty-mana-cost"></a>**DeclareBlockersReq.empty-mana-cost.**
  *(provisional)* With no blocking cost, `manaCost` `MUST` hold exactly one
  empty entry.
- <a id="DeclareBlockersReq.resp-delta"></a>**DeclareBlockersReq.resp-delta.**
  The server `MUST` apply a `DeclareBlockersResp` as a change to the current
  declaration: each listed row with attackers assigns that blocker, each
  listed row without attackers removes its assignment, and every blocker not
  listed keeps its assignment.
- <a id="DeclareBlockersReq.resp-legal"></a>**DeclareBlockersReq.resp-legal.**
  The server `MUST NOT` apply a row that assigns a blocker to an attacker
  outside that blocker's legal attackers.
- <a id="DeclareBlockersReq.echo"></a>**DeclareBlockersReq.echo.** After
  applying a `DeclareBlockersResp`, the server `MUST` publish a new GSM and
  then a new `DeclareBlockersReq` with that GSM's `gameStateId`, in which
  every assigned blocker's row carries its `selectedAttackerInstanceIds`.
- <a id="DeclareBlockersReq.must-block-rows"></a>**DeclareBlockersReq.must-block-rows.**
  *(provisional)* Grounded for an attacker that must be blocked if able, with
  no blocking cost: while no creature blocks it, every unassigned row that
  offers that attacker `MUST` carry `mustBlock=true`.
- <a id="DeclareBlockersReq.must-block-echo"></a>**DeclareBlockersReq.must-block-echo.**
  *(provisional)* Same scope: once a creature blocks that attacker, the echo
  `MUST NOT` carry `mustBlock` on the unassigned rows the requirement no
  longer binds.
- <a id="DeclareBlockersReq.must-block-submit"></a>**DeclareBlockersReq.must-block-submit.**
  *(provisional)* Same scope: the server `MUST` refuse a `SubmitBlockersReq`
  while the requirement can still be met, answering `IllegalRequest` with
  `FailureReason_UnexpectedMessage` and a fresh `DeclareBlockersReq`.
- <a id="DeclareBlockersReq.submit-commits"></a>**DeclareBlockersReq.submit-commits.**
  The server `MUST NOT` commit blocks before it accepts a `SubmitBlockersReq`
  for the newest request. When declaring no blockers is legal under the
  blocking requirements (CR 509.1c), it `MUST` accept one with no assigned
  blocker as declaring no blocks.

## Open points

- When is a `BlockWarningType_InsufficientBlockers` warning raised: only when
  an attacker has some but too few blockers, or also when it has none?
- Which other `BlockWarningType` values exist, and does a warning stop
  `SubmitBlockersReq` from being accepted?
- When a creature that can block several attackers adds a second one, does
  the response row name only the new attacker or the whole selection? The
  server accepts both.
- Does a creature that must block any attacker if able, or an attacker that
  every able creature must block, show as `mustBlock` rows, and which
  `BlockWarningType` does each raise?
- Is `BlockWarningType_MustBeBlocked` raised when a creature that could
  block the attacker is already blocking another one?
- How are blocking costs carried in `manaCost`?

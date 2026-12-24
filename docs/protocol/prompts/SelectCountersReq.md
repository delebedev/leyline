---
summary: "SelectCountersReq: choose which counters to remove from objects as an ability resolves; the offered counters, the way to decline, response and open points."
entity: prompt/SelectCountersReq
---
# SelectCountersReq

`SelectCountersReq` asks a player to choose counters on objects, such as for
"you may remove a counter from this creature". One request asks both whether to
remove a counter and which one.

## Request

| Field | Role |
|---|---|
| `systemSeatIds` | The choosing player. |
| `msgId` | Echoed by the response as `respId`. |
| `gameStateId` | The GSM the choice is made against. |
| `prompt` | The instruction, `15539` for removing a counter from the source, with two `CardId` parameters: the source card and `0`. |
| `allowCancel` | `AllowCancel_Continue` when the player may choose no counter. |

| `selectCountersReq` field | Role |
|---|---|
| `counterPairs` | One row per object and kind of counter on it. |
| `minSel`, `maxSel` | The fewest and most counters chosen when the player chooses any. |
| `sourceId` | The resolving ability on the stack. |

| `counterPairs` field | Role |
|---|---|
| `instanceId` | The object that has the counters. |
| `counterType` | The kind, as a `CounterType` value. |
| `count` | How many of that kind the object has. |

## Candidate identity

A candidate is a kind of counter on an object, not a single counter: two -1/-1
counters on one creature are one row with `count` `2`. `sourceId` is the
ability and the first `CardId` parameter is its card.

## Response

The client answers with `ClientMessageType_SelectCountersResp`, correlated as
in [the message stream](../stream/messages.md#Messages.resp-correlates). Its
`selections` use the shape of `counterPairs`. A player who removes nothing
declines the request.

## Lifecycle

1. The ability starts to resolve; the GSM carries `ResolutionStart`.
2. `SelectCountersReq` follows in the same batch, even when the object has only
   one kind of counter, since the player may still decline.
3. When a counter is removed, the result is a
   [CounterRemoved](../annotations/Counter.md) row, and anything that depends
   on the removal follows.

## Sibling forms

[PayCostsReq](PayCostsReq.md) gathers counters to pay a cost and asks for an
amount per object, not for a kind.

## Contract

- <a id="SelectCountersReq.pairs"></a>**SelectCountersReq.pairs.**
  *(provisional)* `counterPairs` `MUST` have one row for each kind of counter
  on an object, with the number of that kind in `count`. This is grounded for
  one object with one kind of counter.
- <a id="SelectCountersReq.optional"></a>**SelectCountersReq.optional.**
  *(provisional)* An optional removal by a resolving ability `MUST` be one
  request with `allowCancel` `AllowCancel_Continue` and `minSel` `1`, with no
  separate yes-or-no question before it.
- <a id="SelectCountersReq.source"></a>**SelectCountersReq.source.**
  *(provisional)* `sourceId` `MUST` be the resolving ability, and the first
  `CardId` prompt parameter the card it came from.

## Open points

- Does a declined request come back as a `SelectCountersResp` without
  `selections` or as a cancel?
- How are the counters offered when an object has two or more kinds?
- Which prompt IDs do other effects use?

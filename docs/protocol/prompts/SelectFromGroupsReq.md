---
summary: "SelectFromGroupsReq: choose objects from several groups at once, such as one of each permanent type to sacrifice; group rows, totals and overlapping groups."
entity: prompt/SelectFromGroupsReq
---
# SelectFromGroupsReq

`SelectFromGroupsReq` asks a player to choose objects where each must fill a
role, such as "sacrifice an artifact, a creature and a land". Every role is a
group, and one request covers all of them.

Enum values below are written without their type prefix: `SingleGroup` is
`GroupingStyle_SingleGroup`.

## Request

| Field | Role |
|---|---|
| `systemSeatIds` | The choosing player. |
| `msgId` | Echoed by the response as `respId`. |
| `gameStateId` | The GSM the choice is made against. |
| `prompt` | The instruction, specific to the effect, with one `CardId` parameter naming the source card. |
| `allowCancel` | `AllowCancel_No` while an ability resolves. |

| `selectFromGroupsReq` field | Role |
|---|---|
| `groups` | One row per role: `groupId`, the legal `ids`, and `minSelect` and `maxSelect` for that role. A role with no legal object has no row. |
| `minTotalSel`, `maxTotalSel` | The fewest and most objects chosen in total. |
| `groupingStyle` | `SingleGroup`. |
| `sourceId` | The resolving ability on the stack. |

A `groupId` identifies a group within one request only.

## Candidate identity

Every ID in `groups` is a permanent the player controls. An object that can
fill two roles is listed in both groups. `minTotalSel` can
then be lower than the number of groups: with an artifact creature as the only
artifact, two objects can fill the three roles.

## Response

The client answers with `ClientMessageType_SelectFromGroupsResp`, correlated
as in [the message stream](../stream/messages.md#Messages.resp-correlates).

## Lifecycle

1. The ability resolves up to the choice, and a GSM publishes what happened
   before it, such as a discard.
2. `SelectFromGroupsReq` follows in the same batch.

## Sibling forms

[SearchFromGroupsReq](SearchFromGroupsReq.md) searches a hidden zone, and its
groups never share a card. [SelectNReq](SelectNReq.md) chooses from one set.

## Contract

- <a id="SelectFromGroupsReq.one-request"></a>**SelectFromGroupsReq.one-request.**
  *(provisional)* A choice of one object for each of several roles `MUST` be
  one request with one group per role that has a legal object. This is grounded
  for sacrifices during a resolution.
- <a id="SelectFromGroupsReq.overlap"></a>**SelectFromGroupsReq.overlap.**
  *(provisional)* An object that can fill several roles `MUST` appear in each
  of their groups.

## Open points

- How does the answer name an object that fills two roles?
- Which other effects use this request, and with which `groupingStyle`?

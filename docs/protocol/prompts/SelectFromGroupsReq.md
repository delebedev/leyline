---
summary: "SelectFromGroupsReq: choose objects from several groups at once, such as one of each permanent type to sacrifice, or up to one card of each kind among revealed cards; group rows, totals and overlapping groups."
entity: prompt/SelectFromGroupsReq
---
# SelectFromGroupsReq

`SelectFromGroupsReq` asks a player to choose objects where each must fill a
role: "sacrifice an artifact, a creature and a land", or "put a creature card
and/or a land card from among them into your hand". Every role is a group, and
one request covers all of them.

Enum values below are written without their type prefix: `SingleGroup` is
`GroupingStyle_SingleGroup`.

## Request

| Field | Role |
|---|---|
| `systemSeatIds` | The choosing player. |
| `msgId` | Echoed by the response as `respId`. |
| `gameStateId` | The GSM the choice is made against. |
| `prompt` | The instruction, specific to the effect, with one `CardId` parameter naming the source card. |
| `allowCancel` | `No` for a mandatory choice, `Continue` when the player may choose nothing. |

| `selectFromGroupsReq` field | Role |
|---|---|
| `groups` | One row per role: `groupId`, the legal `ids`, and `minSelect` and `maxSelect` for that role. `minSelect` is absent when the role may stay empty. A role with no legal object has no row. |
| `minTotalSel`, `maxTotalSel` | The fewest and most objects chosen in total. |
| `groupingStyle` | `SingleGroup`. |
| `unfilteredIds` | For a choice among revealed cards, every revealed card, legal or not. Absent for permanents. |
| `sourceId` | The resolving spell or ability on the stack. |

A `groupId` identifies a group within one request only.

## Candidate identity

The IDs in `groups` are permanents the player controls, or cards revealed from
the library. An object that can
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
  for a mandatory sacrifice and for an optional pick among revealed cards.
- <a id="SelectFromGroupsReq.overlap"></a>**SelectFromGroupsReq.overlap.**
  *(provisional)* An object that can fill several roles `MUST` appear in each
  of their groups.

## Open points

- How does the answer name an object that fills two roles?
- Which other effects use this request, and with which `groupingStyle`?

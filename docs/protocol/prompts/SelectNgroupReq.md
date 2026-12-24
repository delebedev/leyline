---
summary: "SelectNgroupReq: choose one or more whole groups, such as one of two piles; face-down piles, group identity and open points."
entity: prompt/SelectNgroupReq
---
# SelectNgroupReq

`SelectNgroupReq` asks a player to choose whole groups of objects, such as one
of the two piles another player has just made. The player cannot change what is
in a group.

## Request

| Field | Role |
|---|---|
| `systemSeatIds` | The choosing player. |
| `msgId` | Echoed by the response as `respId`. |
| `gameStateId` | The GSM the choice is made against. |
| `prompt` | The instruction, `165` for a pile, with one `CardId` parameter naming the source card. |
| `allowCancel` | `AllowCancel_No`. |

| `selectNGroupReq` field | Role |
|---|---|
| `groups` | One row per group: `groupId`, the members in `ids`, and `isFacedown` `true` for a face-down pile. |
| `minSel`, `maxSel` | The fewest and most groups chosen. Both are `1` for a pile. |
| `sourceId` | The resolving ability or spell on the stack. |

## Candidate identity

The choice is of groups, not cards. `groupId` is the pile's `group_id` from
[GroupedIds](../annotations/GroupedIds.md) when the pile has such a row. A
face-down pile lists its members' instance IDs, so the player sees how many
cards it has; the card objects behind those IDs are not shown.

## Response

The shape of the answer is an open point. It is correlated as in
[the message stream](../stream/messages.md#Messages.resp-correlates).

## Lifecycle

1. One player separates the cards through [GroupReq](GroupReq.md).
2. A GSM shows the result: face-up cards become visible to both players and
   their pile has a `GroupedIds` row.
3. `SelectNgroupReq` asks the other player to choose.
4. The effect moves the piles to their zones.

## Sibling forms

| Request | Difference |
|---|---|
| [GroupReq](GroupReq.md) | Makes the groups. |
| [SelectNReq](SelectNReq.md) | Chooses single values from one set. |
| [SelectFromGroupsReq](SelectFromGroupsReq.md) | Chooses objects within several groups at once. |

## Contract

- <a id="SelectNgroupReq.piles"></a>**SelectNgroupReq.piles.** *(provisional)*
  A choice between two piles `MUST` have one `groups` row for each pile, with
  `minSel` and `maxSel` `1`. This is grounded for piles that both have members.
- <a id="SelectNgroupReq.facedown"></a>**SelectNgroupReq.facedown.**
  *(provisional)* A face-down pile `MUST` have `isFacedown` `true` and list its
  members' instance IDs in `ids`.
- <a id="SelectNgroupReq.group-id"></a>**SelectNgroupReq.group-id.**
  *(provisional)* For a face-up pile, `groupId` `MUST` equal the `group_id` of
  that pile's `GroupedIds` row.

## Open points

- Which client message and field carry the chosen group IDs?
- Does an empty pile have a row in `groups`?
- Is the chosen pile recorded by an annotation before its cards move?
- Which effects ask for more than one group?

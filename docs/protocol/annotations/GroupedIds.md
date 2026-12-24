---
summary: "GroupedIds: the piles made while an effect resolves, one row per pile, from the split until the piles are used."
entity: annotation/GroupedIds
---
# GroupedIds

## Meaning

`GroupedIds` is a persistent annotation that shows which cards or permanents
are in the same pile after a player has separated them. It lets both players
see the piles while one of them is chosen.

## Rules grounding

Some effects have one player separate objects into two piles and another
player choose between them. A pile can be empty (CR 700.3).

## Fields

| Field | Role |
|---|---|
| `affectorId` | The spell or ability on the stack that asked for the piles. |
| `affectedIds` | The members of the pile. |
| `group_id` | The pile's ID. |

## Identity model

`group_id` identifies a pile within the match. A
[SelectNgroupReq](../prompts/SelectNgroupReq.md) that offers the pile names the
same ID in `groupId`. The members keep their instance IDs while they are in a
pile.

## Lifecycle

1. A [GroupReq](../prompts/GroupReq.md) asks a player to make the piles.
2. The next GSM carries one row per pile that has members. An empty pile has
   no row.
3. The pile is chosen, through `SelectNgroupReq` when a player chooses whole
   piles.
4. The GSM that moves the members deletes the rows.

## Sibling shapes

[DisplayCardUnderCard](DisplayCardUnderCard.md) ties one card to a permanent
for as long as an effect lasts. `GroupedIds` ties cards to each other, and only
during one resolution.

## Contract

- <a id="GroupedIds.one-per-pile"></a>**GroupedIds.one-per-pile.** After a
  player separates permanents or face-up cards into piles, the server `MUST`
  publish one persistent `GroupedIds` row for each pile that has members.
- <a id="GroupedIds.affector"></a>**GroupedIds.affector.** `affectorId` `MUST`
  be the stack object that asked for the piles.
- <a id="GroupedIds.retire"></a>**GroupedIds.retire.** The rows `MUST` be
  deleted in the GSM that moves the piles' members.

## Open points

- Does a face-down pile have a row for the player who may not see it, and for
  the player who made it?

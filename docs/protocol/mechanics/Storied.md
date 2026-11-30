---
summary: "Storied: the player-owned Storied count row, the Enduring Story detail and designation gained at three artifacts, legendaries and/or Sagas, and the enduring story that stays when the count drops."
entity: mechanic/Storied
---
# Storied

Storied counts the artifacts, legendary permanents and Sagas a player controls
and, once they control three or more, gives that player an enduring story for
the rest of the game. The count is a persistent
[AbilityWordActive](../annotations/AbilityWordActive.md) row owned by the
player; the enduring story is a `GainDesignation` row and a persistent
`Designation` row on the player's seat, plus an `Enduring Story` detail on the
count row.

## Rules grounding

Storied means "If you control three or more artifacts, legendaries, and/or
Sagas, you have an enduring story for the rest of the game" (CR 702.195a). A
permanent that is more than one of those counts once. The enduring story is a
designation with no rules meaning of its own; cards refer to it with "as long
as you have an enduring story" or "if you have an enduring story"
(CR 702.195b).

## Surfaces

| Surface | Entity pages | Storied values |
|---|---|---|
| Count | [AbilityWordActive](../annotations/AbilityWordActive.md) | `AbilityWordName` `Storied`, `threshold` `3`, `value` the qualifying permanent count |
| Enduring story | `GainDesignation`, [Designation](../designations/README.md) | `DesignationType` `25`, `PromptMessage` `186` on the persistent row |
| Enduring story on the count | [AbilityWordActive](../annotations/AbilityWordActive.md) | `Enduring Story` `1` |

## Count lifecycle

1. While its controller has a Storied permanent, the game carries one
   persistent `AbilityWordActive` row with the player's seat as `affectorId`,
   the Storied permanents in `affectedIds`, `AbilityWordName` `Storied`,
   `threshold` `3` and `value` the number of permanents the player controls
   that are artifacts, legendary or Sagas, each counted once.
2. Each change to that number or to the set of Storied permanents republishes
   the row under the same annotation ID.

## Enduring story lifecycle

1. The GSM in which the count first reaches `3` or more while the player has
   no enduring story, such as when a third qualifying permanent enters, carries
   a transient `GainDesignation` with the seat as `affectorId` and
   `affectedIds` and `DesignationType` `25`.
2. The same GSM creates a persistent `Designation` row on the seat with
   `DesignationType` `25` and `PromptMessage` `186`, and adds the integer
   `Enduring Story` `1` to the count row.
3. Later GSMs keep the `Designation` row when `value` falls below `3` and
   after the last Storied permanent leaves the battlefield. While the count row
   is present it keeps the `Enduring Story` detail, also below `3`. No
   `LoseDesignation` row is published.

Continuous effects that depend on the enduring story, such as a granted ward,
apply in the same GSM and are published on their own layered-effect rows.

## Sibling shapes

[Ascend](Ascend.md) has the same shape: a seat-owned count row and a lasting
seat designation, with `threshold` `10`, every permanent counted,
`DesignationType` `6` and the `City's Blessing` detail.

## Contract

- <a id="Storied.count"></a>**Storied.count.** The Storied row `MUST` name the
  player's seat as `affectorId` and the player's Storied permanents in
  `affectedIds`, with `threshold` `3` and `value` the number of artifacts,
  legendary permanents and Sagas the player controls, each counted once.
- <a id="Storied.enduring-story"></a>**Storied.enduring-story.** The GSM in
  which a player gets an enduring story `MUST` carry `GainDesignation` and a
  new persistent `Designation` row on the seat, both with `DesignationType`
  `25`, the persistent row with `PromptMessage` `186`, and `MUST` add
  `Enduring Story` `1` to the Storied row.
- <a id="Storied.enduring-story-stays"></a>**Storied.enduring-story-stays.**
  *(provisional)* Once given, the `Designation` row `MUST` stay when `value`
  falls below `3` and after the Storied permanents leave the battlefield, and
  the Storied row `MUST` keep the `Enduring Story` detail while it is
  present.

## Open points

- Does the count row stay once the player controls no Storied permanent?
- Is the count row published while a Storied permanent spell is on the stack?
- Is the `Enduring Story` object ever published as a game object, or is it
  drawn by the client from the designation alone?

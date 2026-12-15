---
summary: "The Ring's public Command emblem, earned ability rows, and the Ring-bearer designation."
entity: mechanic/TheRingTemptsYou
---
# The Ring Tempts You

## Meaning

The first temptation establishes a Ring emblem for the tempted player. Each
of the first four temptations adds an ability to the emblem. The player may
select their current Ring-bearer again when offered a choice (CR 701.54).

## Object model

| Surface | Identity |
|---|---|
| [Emblem](../object_types/Emblem.md) | Public object in Command with `grpId` and `overlayGrpId` `2`, `objectSourceGrpId` `87496`, and `parentId` naming the spell or ability that first tempted the player. |
| First earned row | `169427`. The Ring-bearer becomes legendary and creatures with greater power cannot block it. |
| Second earned row | `169428`. An attack by the Ring-bearer triggers a draw followed by a discard. |
| Third earned row | `169429`. A creature blocking the Ring-bearer is sacrificed at end of combat. |
| Fourth earned row | `169430`. Combat damage to a player by the Ring-bearer triggers loss of life for each opponent. |
| Ring-bearer | Persistent `Designation` with Int32 `DesignationType` `14`, the tempted seat as `affectorId`, and the chosen creature instance as the sole entry of `affectedIds`. |

## Lifecycle

1. The first temptation introduces the emblem in Command. The emblem keeps
   its original identity and parent as it gains abilities.
2. The bearer selection is a resolution choice through
   [SelectNReq](../prompts/SelectNReq.md). The selected value is a creature
   instance ID.
3. A newly chosen bearer gets the designation. Keeping the same bearer
   preserves the existing row. Moving the mark retires the old row.
4. The bearer row ends when the creature leaves the battlefield or the
   tempted player loses control of it. The player keeps the emblem and its
   earned abilities.
5. An earned triggered ability uses a separate Ability object whose parent
   is the Ring emblem in Command.

## Contract

- <a id="TheRingTemptsYou.emblem"></a>**TheRingTemptsYou.emblem.** The Ring
  `MUST` be a public Command emblem with both group IDs `2` and
  `objectSourceGrpId` `87496`. Its first two earned abilities `MUST` use
  `169427` and `169428`, published as each is earned on the same object.
- <a id="TheRingTemptsYou.bearer"></a>**TheRingTemptsYou.bearer.** A
  Ring-bearer `MUST` have a persistent `Designation` of type `14` from
  the tempted seat to the chosen creature. Reselecting the same creature
  `MUST` leave the designation in place.

## Open points

- What are the complete emission shapes for the third and fourth earned
  abilities and the associated temporary effects?
- How is the seat's temptation history count updated across later temptations?

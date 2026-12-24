---
summary: "CastRight and CastLeft actions: casting one half of a split card; the parent-card offer, the facetId that names the half, the permission pair outside the hand, and the accepted action type."
entity: action/CastRight
---
# CastRight

`CastRight` offers to cast the right half of a split card, and `CastLeft` the
left half. The two are symmetric in every field. The offer names the parent card
and selects the half through `facetId`, the half's companion, so the action type
is narrower than an alternative-cost [`Cast`](Cast.md).

## Meaning and object model

| Stage | Object |
|---|---|
| Hand, exile or graveyard | Parent split `Card` with `SplitLeft` and `SplitRight` companions. |
| Offer | `instanceId` is the parent card; `facetId` is the half's companion. |
| Stack | A `Card` instance carrying the right half's `grpId`. |
| After resolution | The parent card in its destination zone with a fresh companion pair. |

The parent card is the zone-bearing object. A split card's halves are not
separately playable zone objects; the action names one of them without moving
it.

## Offer

| Field | Role |
|---|---|
| `actionType` | `CastRight`, or `CastLeft` for the left half. |
| `instanceId`, `grpId` | The parent split card. |
| `facetId` | The `SplitRight` companion, or `SplitLeft` for `CastLeft`. |
| `manaCost` | The half's cost. |
| `sourceId`, `abilityGrpId` | Only on a cast an effect permits, such as from exile or by aftermath from the graveyard: the object and the ability that give the permission. |

A split card in hand with both halves castable has two offers, one per half. The
permission pair is the one [CastOmen](CastOmen.md#CastOmen.permission-pair)
carries.

## Lifecycle

1. The client submits the `CastRight` action.
2. The parent card is reallocated to a Stack instance, with `ObjectIdChanged`
   then a `ZoneTransfer` carrying `category` `CastSpell`.
3. The stack card carries the selected half's `grpId`. Targeting and payment
   follow the ordinary spell path.
4. `UserActionTaken` records `actionType` `11`, or `10` for the left half.

## Sibling shapes

| Axis | `CastRight` | `CastMdfc` | `PlayMdfc` | `CastAdventure` |
|---|---|---|---|---|
| Action identity | parent split card | parent modal double-faced card | parent modal double-faced card | parent Adventure card |
| Selected half or face | `facetId` names the companion | `grpId` names the spell face | none | none |
| Cost | right half's cost | selected spell face | none | Adventure face |
| Accepted `actionType` | `11` | `18` | `19` | `16` |

## Contract

- <a id="CastRight.parent-instance"></a>**CastRight.parent-instance.** The
  offer's `instanceId` `MUST` name the parent split card, and `MUST NOT` name
  either half companion.
- <a id="CastRight.half"></a>**CastRight.half.** The offer's `facetId` `MUST`
  name the companion of the offered half, and its `grpId` `MUST` be the parent
  card's.
- <a id="CastRight.permission-pair"></a>**CastRight.permission-pair.** An offer
  from the hand `MUST NOT` carry `sourceId` or `abilityGrpId`. An offer that rests
  on another object's permission `MUST` carry both.
- <a id="CastRight.face-cost"></a>**CastRight.face-cost.** The offer's
  `manaCost` `MUST` be the right half's cost.
- <a id="CastRight.accepted"></a>**CastRight.accepted.** An accepted cast from the
  hand `MUST` be recorded by `UserActionTaken` with `actionType` `11` for the right
  half and `10` for the left, and `abilityGrpId` `0`.

## Open points

- Does the accepted row of a permitted cast echo the permission's `abilityGrpId`?
- How is the fused cast of both halves of a split card with Fuse offered?

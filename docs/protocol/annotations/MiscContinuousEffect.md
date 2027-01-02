---
summary: "MiscContinuousEffect annotation: persistent continuous effect on a player without its own annotation family; maximum-hand-size, additional-land, extra-phase and extra-turn branches, companion types, identities and retirement."
entity: annotation/MiscContinuousEffect
---
# MiscContinuousEffect

## Meaning

Some continuous effects change a player's rules rather than a card's
characteristics: a changed maximum hand size, an additional land play each turn, an
additional combat phase, or an extra turn. `MiscContinuousEffect` publishes such an effect
as a persistent row on the player. The branch is selected by which detail
keys are present.

## Variants

| Branch | Detail keys | Also typed |
|---|---|---|
| Maximum hand size | `MaxHandSize`, `effect_id` | `LayeredEffect` |
| Additional land plays | `additional_lands`, `SourceParent`, `grpid`, `QualificationType`, `QualificationSubtype` | [Qualification](Qualification.md) |
| Extra phase | `extra_phases`, `grpid` | none |
| Extra turn | `extra_turns` | none |

The branches are separate shapes. A key from one branch is not present, or
defaulted, on another.

## Fields

| Field | Role |
|---|---|
| `affectorId` | The source: the permanent for a hand-size rule, the resolving spell or trigger's parent for a temporary land grant, or the stack ability for an extra phase. Absent on an extra turn. |
| `affectedIds` | The seat of the affected player, as a one-element list. |
| `MaxHandSize` | The maximum hand size. "No maximum hand size" is `2147483647`. |
| `effect_id` | The effect identity introduced by [LayeredEffectCreated](LayeredEffectCreated.md). |
| `additional_lands` | The number of additional land plays. |
| `SourceParent` | The source object, the same ID as `affectorId`. |
| `grpid` | The ability definition that grants the land play or the extra phase. |
| `QualificationType`, `QualificationSubtype` | The `Qualification` fields of the land-play permission. |
| `extra_phases` | The `Phase` value of the additional phase, `3` for combat. |
| `extra_turns` | The number of extra turns the player will take. |

## Identity model

`affectedIds` holds a seat ID, never an object. `affectorId` and
`SourceParent` are instance IDs; `grpid` is an ability definition;
`effect_id` is an effect identity (see
[identity and zones](../model/identity-and-zones.md) and
[enums](../model/enums.md)).

## Lifecycle

1. The effect starts, typically when its source resolves or enters the
   battlefield. In that GSM, a `LayeredEffectCreated` for `effect_id` comes
   first on the maximum-hand-size branch, and the row appears.
2. The row stays while the effect applies.
3. The row is deleted when the effect ends, for example when its source
   leaves the battlefield. `LayeredEffectDestroyed` for `effect_id` can
   accompany the deletion.

An extra-turn row appears inside the resolution of the effect that grants the
turn, between its `ResolutionStart` and `ResolutionComplete` in `id` order. It
is deleted in the first GSM of the extra turn.

A one-turn land grant from a spell names the spell's stack instance, not its
graveyard instance. A grant from a triggered ability such as the first chapter
of Azusa's Many Journeys names the parent permanent, not the triggered ability
instance. Playing the extra land does not retire the row. The row survives
the source's departure and is removed when the grant expires.

## Sibling shapes

The card-level families, such as [ModifiedType](ModifiedType.md),
[AddAbility](AddAbility.md) or `ModifiedPower`, describe changes to objects.
`MiscContinuousEffect` names a player, not an object.

## Contract

- <a id="MiscContinuousEffect.persistent"></a>**MiscContinuousEffect.persistent.**
  `MiscContinuousEffect` `MUST` be carried in `persistentAnnotations`, with
  one seat ID in `affectedIds`.
- <a id="MiscContinuousEffect.hand-size-layered"></a>**MiscContinuousEffect.hand-size-layered.**
  A row with `MaxHandSize` `MUST` also be typed `LayeredEffect` and carry
  `effect_id`.
- <a id="MiscContinuousEffect.hand-size-finite"></a>**MiscContinuousEffect.hand-size-finite.**
  *(provisional)* For a lone fixed numeric battlefield rule that sets or reduces
  a player's maximum hand size, the row's `MaxHandSize` `MUST` carry the
  resulting limit, not the amount of the adjustment.
- <a id="MiscContinuousEffect.land-qualification"></a>**MiscContinuousEffect.land-qualification.**
  *(provisional)* A one-turn grant of one additional land play from a spell
  or a battlefield trigger `MUST` carry both `MiscContinuousEffect` and
  `Qualification`, with `SourceParent` equal to `affectorId`.
- <a id="MiscContinuousEffect.extra-turn"></a>**MiscContinuousEffect.extra-turn.**
  *(provisional)* A row with `extra_turns` `MUST NOT` carry an `affectorId`,
  and `MUST` be deleted when the extra turn begins. This is grounded for one
  extra turn.

## Open points

- When does a hand-size row end with `LayeredEffectDestroyed`, and when
  without?
- How do finite rows describe several modifiers on the same player or a
  variable maximum that changes while the permanent stays on the battlefield?
- How are permanent static grants or multiple additional land plays published?
- When a player has several extra turns waiting, does one row count down or
  does each turn have its own?
- How are other player-level effects published?

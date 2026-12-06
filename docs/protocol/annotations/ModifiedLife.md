---
summary: "ModifiedLife annotation: a player's life total changed; signed amount, the object that changed it, and where the row sits beside damage and resolution rows."
entity: annotation/ModifiedLife
---
# ModifiedLife

## Meaning

`ModifiedLife` reports that a player's life total changed, by the signed
amount in `life`: positive for a gain, negative for a loss. It is the
client's signal to update the life total and to show what changed it.

## Rules grounding

Life changes through damage dealt to a player (CR 120.3a), through spells and
abilities that make a player gain or lose life (CR 119.3), through lifelink
(CR 702.15b), and through costs that pay life (CR 119.4). Each of these has
an object behind it: the damage source, the spell or ability, the creature
with lifelink, or the spell or ability whose cost was paid.

## Variants

Transient only. A row is never restated or retired.

## Fields

| Field | Role |
|---|---|
| `affectorId` | The object that changed the life total: the damage source, the resolving spell or ability instance, the creature whose lifelink damage gained the life, or the spell or ability whose cost paid it. |
| `affectedIds` | The player, as a one-element list holding the seat number. |
| `life` | The signed change. |

## Identity model

`affectedIds` holds a seat number, not an instance ID. `affectorId` is an
instance ID. A resolving spell is named by its stack ID, the same ID its
`ResolutionStart` names; an ability by its ability instance ID; a creature
dealing combat damage by its battlefield ID. A spell whose cost pays life is
named by the ID it has on the stack while it is cast.

## Lifecycle

The row appears in the GSM where the life total changes. For damage, it
follows the `DamageDealt` rows for that player, and a loss is preceded by a
[SyntheticEvent](SyntheticEvent.md) row of `type` `1`. For an effect, it sits
inside the resolution, between `ResolutionStart` and `ResolutionComplete`.
[Annotation ordering](../stream/annotation-ordering.md) owns the order within
the GSM.

## Sibling shapes

[DamageDealt](DamageDealt.md) reports the damage; `ModifiedLife` reports its
effect on the life total, and a player who can't lose life gets the first
without the second. `LossOfGame` follows when the total reaches 0.

## Contract

- <a id="ModifiedLife.affector"></a>**ModifiedLife.affector.** A
  `ModifiedLife` row `MUST` carry an `affectorId` naming the object that
  changed the life total.

## Open points

- When does `affectorId` name a replacement effect rather than an object?
- Does combat damage from several sources to one player produce one row or
  one row per source?

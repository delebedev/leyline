---
summary: "ModifiedColor annotation: persistent color change, with Set and Add variants."
entity: annotation/ModifiedColor
---
# ModifiedColor

## Meaning

`ModifiedColor` attributes a color-changing effect to its source. The
affected object's `color` field holds the result after all effects apply
(CR 613.1e); the row describes only this effect's colors.

## Variants

`Set` replaces colors, including a set to colorless. `Add` adds colors
without replacing the previous ones. The object's colorless result has
an empty `color` list even though the Set row names Colorless explicitly.

## Fields

| Field | Role |
|---|---|
| `affectorId` | Instance of the source, such as the Aura on the battlefield. |
| `affectedIds` | Instances subject to the color change. |
| `color` | Int32 `CardColor` values for this effect. |
| `modificationType` | String `Set` or `Add`. |
| `effect_id` | [LayeredEffect](LayeredEffect.md) identity. |
| `sourceAbilityGRPID` | Definition of the ability that supplied the effect, when present. |
| `perpetualAffectedId` | Instance on the perpetual branch. |

## Lifecycle

The color row persists independently of other characteristics changed by
the same source. The continuous effect lifecycle introduces its
`effect_id` and retires the row when the effect ends.

## Contract

- <a id="ModifiedColor.aura-set"></a>**ModifiedColor.aura-set.**
  The color replacement by Witness Protection or Imprisoned in the Moon
  `MUST` be a persistent row typed `ModifiedColor` and `LayeredEffect`,
  with string `modificationType` set to `Set`.
- <a id="ModifiedColor.aura-colors"></a>**ModifiedColor.aura-colors.**
  The Set row's `color` `MUST` list Green then White for Witness Protection,
  or a single Colorless value for Imprisoned in the Moon.

## Open points

- What selects the order of colors for other multicolor effects?

---
summary: "ModifiedPower and ModifiedToughness annotations: persistent co-types marking a power or toughness change on its counter or continuous-effect row."
entity: annotation/ModifiedPower
---
# ModifiedPower

## Meaning

`ModifiedPower` and `ModifiedToughness` mark that an object's power or
toughness differs from its printed value because of something the client can
show: a +1/+1 or -1/-1 counter, or a continuous effect such as a pump or an
anthem. Neither type stands alone. Each is a co-type on the row that carries
the cause, and that row says which counter or effect it is. The object's own
`power` and `toughness` carry the resulting values. The row never carries
numbers to apply.

## Rules grounding

Counters and effects that change power and toughness apply in layer 7
(CR 613.4).

## Variants

Persistent only. The other type on the row picks the branch:

| Branch | Types | Details |
|---|---|---|
| Counter | `Counter`, with `ModifiedPower` and `ModifiedToughness` | `counter_type`, `count` |
| Effect | `LayeredEffect`, with `ModifiedPower`, `ModifiedToughness` or both | `effect_id`, optional `sourceAbilityGRPID` |

An effect row carries only the co-types for the characteristics it changes.
For example, a +2/+0 pump has `ModifiedPower` but no `ModifiedToughness`.
An animation that sets both base stats of an artifact can publish a separate
identity for each stat. Witness Protection uses both stat types on one row,
separate from the Aura's other effects.

## Fields

| Field | Role |
|---|---|
| `affectedIds` | The objects whose power or toughness is modified. |
| `affectorId` | On effect rows, the object the effect comes from. It is the affected object itself when that object's own ability modifies it. |
| `counter_type` | Counter branch: the counter kind. |
| `count` | Counter branch: how many of that counter the object has. |
| `effect_id` | Effect branch: the continuous effect, shared with its `LayeredEffectCreated` and `LayeredEffectDestroyed`. |
| `sourceAbilityGRPID` | Effect branch: the ability definition that created the effect, when an ability created it. |
| `perpetualAffectedId`, `perpetualPowerMod`, `perpetualToughnessMod` | Effect branch: a digital-only effect that perpetually changes power or toughness. |

## Identity model

`affectedIds` holds instance IDs. `effect_id` is an effect identity, not an
instance ID. `sourceAbilityGRPID` is an ability definition. The visible
P/T animation for a direct pump is `PowerToughnessModCreated`, a separate
transient row.

## Lifecycle

1. The row appears in `persistentAnnotations` when the counter is placed or
   the effect starts to apply.
2. The row is retired through `diffDeletedPersistentAnnotationIds` when the
   last counter is removed or the effect ends.

## Sibling shapes

[LayeredEffectCreated](LayeredEffectCreated.md) and
`PowerToughnessModCreated` are the transient rows for the moment an effect
starts. `ModifiedPower` describes the standing state.

## Contract

- <a id="ModifiedPower.persistent"></a>**ModifiedPower.persistent.**
  A row typed `ModifiedPower` or `ModifiedToughness` `MUST` be carried in
  `persistentAnnotations`.
- <a id="ModifiedPower.co-type"></a>**ModifiedPower.co-type.**
  A row typed `ModifiedPower` or `ModifiedToughness` `MUST` also be typed
  `Counter` or `LayeredEffect`.
- <a id="ModifiedPower.artifact-animation-split"></a>**ModifiedPower.artifact-animation-split.**
  *(provisional)* When a resolution animates a permanent with only Artifact and
  Creature on its type line until end of turn or while its source remains tapped and sets both its base
  power and toughness, the persistent power and toughness rows `MUST`
  have distinct `effect_id` values.
- <a id="ModifiedPower.aura-base-stats"></a>**ModifiedPower.aura-base-stats.**
  Witness Protection's base power and toughness changes `MUST` share one
  `LayeredEffect` row carrying both stat co-types.

## Open points

- When does an effect row created by a resolving ability omit
  `sourceAbilityGRPID`, against
  `LayeredEffect.resolving-ability-source`?

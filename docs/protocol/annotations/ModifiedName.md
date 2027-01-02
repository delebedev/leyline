---
summary: "ModifiedName annotation: persistent source of an overwritten permanent title or a locked Room door."
entity: annotation/ModifiedName
---
# ModifiedName

## Meaning

`ModifiedName` marks an effect on the title of a permanent. On the name
replacement branch the new title is in the object's `name`, not on the
annotation. The title and the printing are separate identities.

## Variants

A name-replacing Aura such as Witness Protection uses a plain
`ModifiedName` and `LayeredEffect` row. A locked Room door uses
`ModifiedName` as one type on its [RemoveAbility](RemoveAbility.md) row
instead.

## Fields

| Field | Role |
|---|---|
| `affectorId` | Instance of the source Aura, or the Room on the locked-door branch. |
| `affectedIds` | Instances whose title is affected. |
| `effect_id` | [LayeredEffect](LayeredEffect.md) identity. |
| `<instanceId>` | Removed ability definitions on the locked-door branch, from `RemoveAbility`. |

## Lifecycle

The Aura's row lasts while its name effect applies. It is retired when that
effect ends, independently of changes from other sources.

## Contract

- <a id="ModifiedName.aura-title"></a>**ModifiedName.aura-title.**
  While Witness Protection supplies the name, the object `MUST` publish
  Legitimate Businessperson in `name` without changing its `grpId` or
  `overlayGrpId` for that name replacement.
- <a id="ModifiedName.aura-row"></a>**ModifiedName.aura-row.**
  Witness Protection's name effect `MUST` publish a persistent
  `ModifiedName` and `LayeredEffect` row with its own `effect_id`.

## Open points

- Which details identify name changes from other sources?

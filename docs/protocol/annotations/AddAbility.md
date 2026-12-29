---
summary: "AddAbility annotation: persistent grant of an ability or keyword to objects by a continuous effect; single, packed and multi-object shapes, identities and the effect_id lifecycle."
entity: annotation/AddAbility
---
# AddAbility

## Meaning

A continuous effect can give an object an ability it does not have on its own,
such as flying from an aura or haste from a spell (CR 613.1f).
`AddAbility` publishes the grant as persistent state and ties it to the
effect's identity, so the grant lasts exactly as long as the effect.

## Variants

Persistent only. A grant tied to an effect identity is typed both `AddAbility`
and `LayeredEffect`. Its shape depends on how many abilities and objects one
effect covers:

| Shape | `grpid` | `affectedIds` | Example |
|---|---|---|---|
| Single grant | One entry | One object | An Equipment giving its creature first strike. |
| Packed grant | One entry per granted ability, aligned with `originalAbilityObjectZcid` | One object | An Aura giving flying and first strike. |
| Shared grant | One entry | Several objects, with one `UniqueAbilityId` entry per object | An anthem giving every creature you control vigilance. |
| Shared grant of a keyword with a cost | One generated ID per object | Several objects, with one `UniqueAbilityId` entry per object | A permanent giving beam me up to each instant card in a graveyard. |

Keywords, activated abilities, triggered abilities, static abilities and
replacement effects all use these shapes. The definition of an ability that is
not a keyword comes from one of two cards:

| Grant | `affectorId` | `grpid` | `originalAbilityObjectZcid` | Example |
|---|---|---|---|---|
| Written on the granting card | The granting card | The granting card's row for the quoted ability | The granting card | An Equipment with "has 'Whenever this creature attacks, ...'". |
| Another card's own ability | The card whose effect gives it | The other card's printed row | The other card | A creature that has the abilities of a card exiled with it. |

A keyword counter's grant is a branch of [Counter](Counter.md): its row is
typed `AddAbility` and `Counter`, carries `count` and `counter_type`, and has
no effect identity.

## Fields

| Field | Role |
|---|---|
| `affectorId` | The object that supplies the grant, such as the Aura, the Equipment or the permanent with the static ability. |
| `affectedIds` | The objects that receive the ability. |
| `grpid` | The granted ability's definition. A granted keyword without a cost or number uses the same shared row as a card that prints it: haste is 9 and hexproof is 10 either way. |
| `UniqueAbilityId` | The ability slot the grant occupies on the receiving object. |
| `originalAbilityObjectZcid` | The instance ID of the object the granting ability belongs to; it equals `affectorId` unless the grant gives another card's own ability. |
| `sourceAbilityGRPID` | When present, the definition of the ability that produced the grant. |
| `effect_id` | The effect identity introduced by [LayeredEffectCreated](LayeredEffectCreated.md). |

## Identity model

`grpid` and `sourceAbilityGRPID` are card-database identities, except that a
given flashback or beam me up has a generated ID in `grpid`, described by
[DynamicAbility](DynamicAbility.md).
`UniqueAbilityId` is a per-object ability slot, `originalAbilityObjectZcid` and
the envelope IDs are instance IDs, and `effect_id` is an effect identity. None
of these domains is interchangeable with another, even when two values happen
to be equal.

## Lifecycle

1. The effect begins: `LayeredEffectCreated` introduces its identity.
2. The `AddAbility` row carries that identity as `effect_id` and stays in
   `persistentAnnotations` while the grant applies.
3. The effect ends: `LayeredEffectDestroyed` names the identity and the row is
   deleted.

## Sibling shapes

`RemoveAbility` publishes the opposite modification: abilities an effect takes
away. [DynamicAbility](DynamicAbility.md) can accompany a grant when the granted ability needs a
generated action entry with an explicit cost; it is a separate row, not a
second copy of the grant. Counters that grant keywords publish the grant on
their [Counter](Counter.md) row, not on a row of this shape.

## Contract

- <a id="AddAbility.persistent"></a>**AddAbility.persistent.**
  `AddAbility` `MUST` be carried in `persistentAnnotations`.
- <a id="AddAbility.layered-cotype"></a>**AddAbility.layered-cotype.**
  A row that carries `effect_id` `MUST` also be typed `LayeredEffect`, and a
  row typed `LayeredEffect` `MUST` carry `effect_id`.

- <a id="AddAbility.unique-ability-slot"></a>**AddAbility.unique-ability-slot.**
  *(provisional)* Grounded for keyword grants from static abilities, Auras
  and Equipment. For every object in `affectedIds`, the id of its
  `uniqueAbilities` entry whose `grpId` is the row's `grpid` `MUST` appear in
  the row's `UniqueAbilityId` list. On a row with one affected object and one
  `UniqueAbilityId`, the two are equal. `UniqueAbilityId` `MUST NOT` carry an
  effect identity.
- <a id="AddAbility.copied-ability-origin"></a>**AddAbility.copied-ability-origin.**
  *(provisional)* A grant of another card's own ability `MUST` name that card in
  `originalAbilityObjectZcid` and that card's definition in `grpid`, with the
  card whose effect gives the ability as `affectorId`.

## Open points

- What selects whether a grant carries `sourceAbilityGRPID`?
- How is `UniqueAbilityId` allocated, and how do grants of the same ability
  from independent sources coexist on one object?
- On a row with several affected objects, `UniqueAbilityId` holds one slot
  per object but not in `affectedIds` order: what orders it? A row whose
  grant moves to another object can also keep the earlier object's slot in
  the list next to the new one: when is a stale slot dropped? How do the
  entries align when a row grants several abilities?
- Besides a keyword counter's [Counter](Counter.md) row, what does a row
  without `effect_id` and without `LayeredEffect` represent?

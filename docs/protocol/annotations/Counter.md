---
summary: "Counter, CounterAdded and CounterRemoved annotations: the persistent count of one kind of counter on an object or player, its counter identity, keyword counters that carry their granted ability, and the transient change rows."
entity: annotation/Counter
---
# Counter

## Meaning

`Counter` publishes how many counters of one kind an object or player has,
such as three +1/+1 counters on a creature, four loyalty counters on a
planeswalker or a player's poison total. The row is persistent while at least
one such counter remains. The transient `CounterAdded` and `CounterRemoved`
rows report each change; `Counter` carries the result.

## Rules grounding

A counter is a marker on an object or player that modifies its
characteristics or interacts with a rule or effect (CR 122.1). A keyword
counter, such as a flying counter, makes the permanent it is on have that
keyword (CR 122.1b).

## Variants

`Counter` is persistent; `CounterAdded` and `CounterRemoved` are transient.
The counter kind picks the co-types of the `Counter` row:

| Counter kind | Types | Extra keys | Example |
|---|---|---|---|
| +1/+1 or -1/-1 | `Counter`, `ModifiedPower`, `ModifiedToughness` | none | A +1/+1 counter on a creature. |
| Keyword counter | `AddAbility`, `Counter` | `grpid`, `UniqueAbilityId`, `originalAbilityObjectZcid` | A flying counter on a creature. |
| Any other kind | `Counter` | none | Loyalty, defense, poison, oil. |

## Fields

| Field | Role |
|---|---|
| `affectorId` | The counter identity of this row. |
| `affectedIds` | The one object or player the counters are on. |
| `count` | How many counters of this kind are on it. |
| `counter_type` | The counter kind. |
| `transaction_amount` | `CounterAdded` and `CounterRemoved`: how many counters this change added or removed. |
| `grpid` | Keyword counter: the granted keyword ability's definition. |
| `UniqueAbilityId` | Keyword counter: the ability slot the keyword occupies on the object. |
| `originalAbilityObjectZcid` | Keyword counter: the row's counter identity. |

## Identity model

The counter identity in `affectorId` is neither an instance ID nor an effect
identity. Each new `Counter` row in a game takes the next one, starting at
`4002`, and keeps it for as long as the row lives. `counter_type`, `grpid` and
`UniqueAbilityId` are in the same domains as on
[AddAbility](AddAbility.md): a counter kind, an ability definition and a slot
in the object's `uniqueAbilities`.

## Lifecycle

1. Counters of a kind arrive: `CounterAdded` names the object, the kind and the
   amount, and a new `Counter` row with a new counter identity carries the
   count. For a keyword counter, a `LayeredEffectCreated` with no affector
   introduces an effect identity that the row does not carry.
2. The count changes: `CounterAdded` or `CounterRemoved` reports the change,
   and the `Counter` row is sent again under the same annotation ID and
   counter identity with the new `count`.
3. The last counter of the kind is removed, or the object leaves: the row is
   deleted through `diffDeletedPersistentAnnotationIds`; no row ever has a
   `count` of `0`.

A keyword counter's grant ends when the keyword effect ends while counters
remain, for example when the permanent can't have the keyword: the row is sent
again as a plain `Counter` row under the same ID.

## Sibling shapes

[AddAbility](AddAbility.md) with `LayeredEffect` is the grant a continuous
effect makes; a keyword counter's grant is not published that way.
[ModifiedPower](ModifiedPower.md) owns the P/T change that +1/+1 and -1/-1
counter rows co-type.

## Contract

- <a id="Counter.persistent"></a>**Counter.persistent.**
  `Counter` `MUST` be carried in `persistentAnnotations`, with exactly one
  `affectedIds` entry and Int32 `count` and `counter_type`.
- <a id="Counter.identity"></a>**Counter.identity.**
  A `Counter` row's `affectorId` `MUST` be its counter identity, except on
  a +1/+1 or -1/-1 row typed only `Counter` (see Open points): no other
  `Counter` row of the game has it, rows created later in the game have larger
  ones, and the first is `4002`.
- <a id="Counter.lifecycle"></a>**Counter.lifecycle.**
  When the count changes, the `Counter` row `MUST` keep its annotation ID and
  `affectorId`. When no counter of the kind remains, the row `MUST` be deleted;
  a `Counter` row `MUST NOT` carry a `count` of `0`.
- <a id="Counter.keyword-grant"></a>**Counter.keyword-grant.**
  A keyword counter's `Counter` row `MUST` also be typed `AddAbility` and
  carry `grpid` (the granted keyword ability), `UniqueAbilityId` (the object's
  `uniqueAbilities` entry for that ability) and `originalAbilityObjectZcid`
  equal to its `affectorId`. It `MUST NOT` be typed `LayeredEffect` or carry
  `effect_id`, and the object `MUST NOT` get a separate `AddAbility` row for
  the same grant.
- <a id="Counter.change-rows"></a>**Counter.change-rows.**
  `CounterAdded` and `CounterRemoved` `MUST` be carried in `annotations`, with
  exactly one `affectedIds` entry and Int32 `counter_type` and a positive Int32
  `transaction_amount`.

## Open points

- A few +1/+1 rows have only the `Counter` type and name the object itself as
  `affectorId`; what selects that branch is not known.
- When a keyword counter is removed, the effect introduced when it arrived is
  not seen ending with `LayeredEffectDestroyed`.
- What `CounterAdded` and `CounterRemoved` name as `affectorId` outside a
  resolving spell or ability.

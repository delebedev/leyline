---
summary: "BoonInfo annotation: persistent count of the uses a boon has left; update when it triggers and retirement."
entity: annotation/BoonInfo
---
# BoonInfo

## Meaning

A boon is a digital-only one-shot or limited ability a player holds, such as
"when you cast your next creature spell". `BoonInfo` publishes how many uses
the [Boon](../object_types/Boon.md) object has left.

## Variants

Persistent only, one row per boon, never combined with another type.

## Fields

| Field | Role |
|---|---|
| `affectorId`, `affectedIds` | The boon object's instance ID, in both. |
| `TotalUses` | The number of uses the boon was given. |
| `UsesRemaining` | The number of uses left. |

## Lifecycle

1. The row appears in the GSM that creates the boon, with `UsesRemaining`
   equal to `TotalUses`.
2. When the boon triggers, the GSM that creates its ability publishes the row
   again under the same `id` with one use fewer.
3. After the last use, the row is deleted once the boon has left the Command
   zone.

## Sibling shapes

`AbilityExhausted` counts the uses of an activated ability on a permanent.
[TriggerHolder](../object_types/TriggerHolder.md) holds an ordinary delayed
trigger, which has no use count.

## Contract

- <a id="BoonInfo.persistent"></a>**BoonInfo.persistent.** `BoonInfo` `MUST` be
  carried in `persistentAnnotations`, with the boon object as `affectorId` and
  as the only entry of `affectedIds`.
- <a id="BoonInfo.counts-down"></a>**BoonInfo.counts-down.** *(provisional)* The GSM that
  creates the boon's triggered ability `MUST` publish the row again under its
  existing `id` with `UsesRemaining` reduced by one. This is grounded for a boon
  with one use.

## Open points

- Does a boon with several uses stay in the Command zone between them, with
  only `UsesRemaining` changing?

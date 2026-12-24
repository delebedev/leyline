---
summary: "Boon game object: a digital-only ability a player holds in the Command zone until it triggers; identity, source lineage and retirement."
entity: object_type/Boon
---
# Boon

A `Boon` represents a digital-only ability that a player gets and that waits
for an event, such as "when you cast your next creature spell". The object is
a public member of the Command zone and carries no card characteristics.

## Object model

| Field | Role |
|---|---|
| `instanceId` | The boon object. |
| `grpId`, `overlayGrpId` | `6`, the shared boon identity. |
| `objectSourceGrpId` | The card definition the boon came from. |
| `parentId` | The spell or ability instance that created the boon. |
| `uniqueAbilities[].grpId` | The boon's triggered ability. |

The parent is the resolving ability, which has usually left the stack by the
time the boon triggers.

## Zone and visibility

The boon is listed in the Command zone, visible to both players, with its
player as `ownerSeatId` and `controllerSeatId`.

## Lifecycle

1. The spell or ability that grants the boon resolves. The GSM that completes
   it publishes the object and its [BoonInfo](../annotations/BoonInfo.md) row.
2. The boon triggers. [AbilityInstanceCreated](../annotations/AbilityInstanceCreated.md)
   names the boon as `affectorId`, with `source_zone` `26`.
3. When the ability of the last use has resolved, the object is published in
   Limbo, zone `30`, and the Command zone no longer lists it.

## Sibling shapes

An [Emblem](Emblem.md) also lives in the Command zone but stays for the rest
of the game. A [TriggerHolder](TriggerHolder.md) holds the delayed trigger of
an ordinary effect.

## Contract

- <a id="Boon.identity"></a>**Boon.identity.** *(provisional)* A boon `MUST`
  carry `grpId` `6`, with the granting card's definition in
  `objectSourceGrpId`. This is grounded for a boon with one use.
- <a id="Boon.command-zone"></a>**Boon.command-zone.** A waiting boon `MUST` be
  a public member of the Command zone.

## Open points

- Is a boon that ends without triggering retired the same way?

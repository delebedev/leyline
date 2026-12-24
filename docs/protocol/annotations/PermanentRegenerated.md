---
summary: "PermanentRegenerated annotation: transient event for a permanent that was regenerated instead of destroyed; its place beside the damage rows."
entity: annotation/PermanentRegenerated
---
# PermanentRegenerated

## Meaning

A permanent with a regeneration shield would have been destroyed and was
regenerated instead (CR 701.19). `PermanentRegenerated` marks the moment.

## Variants

Transient only, never combined with another type. It has no details.

## Fields

| Field | Role |
|---|---|
| `affectorId`, `affectedIds` | The regenerated permanent, in both. |

## Lifecycle

For a creature that would die from combat damage, one GSM carries:

1. The [DamageDealt](DamageDealt.md) and life rows.
2. The [ZoneTransfer](ZoneTransfer.md) rows of the creatures that did die.
3. `PermanentRegenerated`.

The same GSM publishes the permanent on the Battlefield under its unchanged
instance ID, tapped, with no damage and no attack or block state, and deletes
its [RegeneratePending](RegeneratePending.md) row.

## Contract

- <a id="PermanentRegenerated.event"></a>**PermanentRegenerated.event.**
  *(provisional)* The GSM in which a permanent is regenerated `MUST` carry the
  row in `annotations`, with the permanent under its unchanged instance ID and
  no details. This is grounded for lethal combat damage.

## Open points

- Where does the row stand when a resolving spell would destroy the permanent?
- Does a permanent that was untapped get a
  [TappedUntappedPermanent](TappedUntappedPermanent.md) row when it is
  regenerated?

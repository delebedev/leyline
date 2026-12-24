---
summary: "PhasedIn annotation: event for a phased-out permanent phasing back in during its controller's untap step; unchanged identity, no source, and its place before the untap rows."
entity: annotation/PhasedIn
---
# PhasedIn

## Meaning

A phased-out permanent phases in during its controller's untap step, before
permanents untap (CR 702.26a, CR 702.26c), and is treated as existing again.
`PhasedIn` marks that return. The departure is [PhasedOut](PhasedOut.md).

## Variants

Transient only, never combined with another type. It has no `affectorId` and
no details.

## Fields

| Field | Role |
|---|---|
| `affectedIds` | The returning permanent, under the instance ID its `PhasedOut` named. |

## Lifecycle

1. [PhaseOrStepModified](PhaseOrStepModified.md) for the untap step.
2. `PhasedIn` for the permanent. The same GSM publishes the object with the
   battlefield's `zoneId` again.
3. The [TappedUntappedPermanent](TappedUntappedPermanent.md) rows of the untap
   step.

## Sibling shapes

[ZoneTransfer](ZoneTransfer.md) and [ObjectIdChanged](ObjectIdChanged.md)
describe zone changes; phasing in is not one (CR 702.26d).

## Contract

These statements are grounded for one permanent returning in its controller's
untap step.

- <a id="PhasedIn.no-source"></a>**PhasedIn.no-source.** *(provisional)*
  `PhasedIn` `MUST` be carried in `annotations` with no `affectorId` and no
  details.
- <a id="PhasedIn.same-identity"></a>**PhasedIn.same-identity.**
  *(provisional)* `affectedIds` `MUST` name the instance ID that the
  permanent's `PhasedOut` named.
- <a id="PhasedIn.before-untap"></a>**PhasedIn.before-untap.** *(provisional)*
  The row `MUST` follow the untap step's `PhaseOrStepModified` and precede its
  `TappedUntappedPermanent` rows.

## Open points

- How are several returning permanents, and attached permanents, ordered?
- Does a permanent phased in by a spell or ability carry an `affectorId`?

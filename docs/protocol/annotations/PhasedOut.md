---
summary: "PhasedOut annotation: event for a permanent phasing out; unchanged identity, zone 12 on the object, and its place inside the resolution."
entity: annotation/PhasedOut
---
# PhasedOut

## Meaning

A permanent that phases out is treated as though it does not exist until it
phases in, but it stays on the battlefield and keeps its identity
(CR 702.26b, CR 702.26d). `PhasedOut` marks the moment it phases out. The
return is [PhasedIn](PhasedIn.md).

## Rules grounding

Phasing is not a zone change (CR 702.26d): no leaves-the-battlefield or
enters-the-battlefield event happens, counters and attachments stay, and the
object keeps its identity. The zone layout reserves zone `12`, PhasedOut
(see [identity and zones](../model/identity-and-zones.md)).

## Variants

Transient only, never combined with another type. It has no details.

## Fields

| Field | Role |
|---|---|
| `affectorId` | The resolving spell or ability that phased the permanent out. |
| `affectedIds` | The permanent, under its unchanged instance ID. |

## Lifecycle

1. [ResolutionStart](ResolutionStart.md) for the spell or ability.
2. `PhasedOut` for the permanent. The same GSM publishes the object with
   `zoneId` `12`. The battlefield zone's member list is not sent again, so the
   permanent stays a member of it.
3. [ResolutionComplete](ResolutionComplete.md) for the spell or ability.

## Sibling shapes

A permanent that is exiled and returned is a new object and gets
[ObjectIdChanged](ObjectIdChanged.md) and [ZoneTransfer](ZoneTransfer.md);
phasing is not such a move.

## Contract

These statements are grounded for one permanent phased out by a resolving
ability.

- <a id="PhasedOut.transient"></a>**PhasedOut.transient.** *(provisional)*
  `PhasedOut` `MUST` be carried in `annotations` with no details, inside the
  resolution of the spell or ability named by its `affectorId`.
- <a id="PhasedOut.same-identity"></a>**PhasedOut.same-identity.**
  *(provisional)* `affectedIds` `MUST` name the permanent by the instance ID
  it had on the battlefield, and the GSM `MUST NOT` carry `ObjectIdChanged` or
  `ZoneTransfer` for it.
- <a id="PhasedOut.zone"></a>**PhasedOut.zone.** *(provisional)* The GSM
  `MUST` publish the permanent with `zoneId` `12`.

## Open points

- What does `affectorId` name when a permanent phases out by its own static
  ability in the untap step?
- What do phasing of several permanents, and of attached permanents, look
  like?

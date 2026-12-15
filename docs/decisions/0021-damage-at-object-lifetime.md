---
summary: "Bind damage to the card's wire identity when the hit occurred and preserve the state-based departures that follow."
read_when:
  - "changing damage attribution or public zone transfers within one frame"
  - "reading departing battlefield characteristics during Forge state-based actions"
---
# ADR 0021 - Bind damage to the object that dealt or took it

## Status

Accepted. [ADR 0008](0008-forge-zone-operation-context.md) covers transfer
causes. [ADR 0019](0019-stack-instance-lifetimes.md) covers stack ability
invocations.

## Context

A creature can enter, deal or take damage, and leave between projections.
The final snapshot can put it in the same graveyard it started in. A
preceding state-based action can also remove a toughness bonus and cause a
second death in the next pass while Forge still has view publication frozen.

## Decision

A damage event records how many zone moves precede it in the closed frame.
The projection uses that position to select a stack or battlefield identity.
An observed two-move path through a public battlefield lifetime gives the
intermediate card its own wire identity. Frame finalization orders the arrival,
its damage, then its retirement. The final projection owns zone membership
and visibility. Synthesized spell histories retain their stack identity.

For cause-less battlefield-to-graveyard moves, read the departing
characteristics from Forge's view with its latest queued type and toughness.
This read leaves view publication frozen. Publish state-based departures in
Forge move order so a later pass follows the move that made it necessary.

## Combat recipients

Forge keeps a band in combat when its defending permanent leaves. The live
band's sentinel records that the defender is gone but identifies no card.
Projection retains the last published permanent recipient from the same
combat and attacking card lifetime. This keeps the relationship addressable
while the old recipient is in Limbo. A Full refresh uses the viewer's committed
combat history even when it has no diff baseline. Projecting the sentinel as
a card would announce an instance with no object or zone membership. In the absence of a
prior published recipient, the attacking state can appear without a target.

## Consequences and alternatives

A snapshot-only lookup can name the prior graveyard identity as the source of
a hit. Extra projection boundaries after every move would subdivide effects
that otherwise share an update. The closed-frame position preserves both
causality and the existing update boundaries. Staging requires a public
intermediate face and matching endpoints. Delayed damage from a source that
already left this intermediate lifetime uses the existing fallback.

## Regression checks

`bail-out-combat-return.yaml` binds damage and life loss to the returned
battlefield ID. `ZoneTransferTest` covers reciprocal damage, prevention and
successive state-based passes. `DamageLifeOwnershipTest` covers the stack ID
for synthesized cast and resolution.

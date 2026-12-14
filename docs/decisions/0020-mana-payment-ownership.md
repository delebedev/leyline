---
summary: "Attribute mana production once and keep each later spend tied to the units Forge consumed."
read_when:
  - "changing sacrifice transfers, automatic payment or companion payments"
  - "attributing source taps or spending mana left from an earlier activation"
---
# ADR 0020 - Separate mana production from spending

## Status

Accepted for automatic spell and companion payments. This decision assigns
ownership before [frame finalization](0013-finalize-annotation-frames-once.md).

## Context

A Treasure can disappear while paying for one spell and still have mana
left for a second. The sacrifice transfer and the cast both have evidence
of the first payment. Emitting the full sequence from both duplicates the
activation. Reconstructing production from the second cast can activate a
source that has already left play. An additional-cost prompt can split the
sacrifice and its payment across frames even for the first spell.

## Decision

Forge chooses the payment. Leyline attributes the observed events before
ordering them. Track production and spending separately.

```text
Before    sacrifice -> activation and payment
          cast      -> same activation and payment again

After     Forge events -> assign units to one producer per payment
                            +-> sacrifice sequence owns claimed units
                            +-> cast owns remaining units
          prompt      -> publish activation with sacrifice
          later spend -> report use of units from the original source
```

1. Match a self-sacrifice to a producing activation and its consuming cast
   by source lifetime, consumer card and root ability. Assign the matching
   payment positions to the sacrifice when both events are in one frame.
   If the sacrifice is projected first, publish and retire the activation
   in the sacrifice frame. The frame that spends its mana emits only the
   payment rows for those units.
2. Derive a tap from the producing ability's cost. A triggered producer can
   add mana as a different permanent taps.
3. For spell and companion payments, retain the Forge mana objects from a
   reported batch and the source instance when known. At each frame boundary
   keep only units still in a pool or an open payment. Use reference identity
   to recognize a later spend. Preserve multiplicity by payment position
   because several units can share a reference. If Forge returns units from a
   cancelled payment to a pool, the pool projection and later payment both
   name the original producer instance.
   A fresh activation produces a fresh batch.

## Consequences and alternatives

Deduplicating final rows by source would suppress a genuine second activation.
Counting mana by color would merge unrelated producers. Replaying a payment
plan would duplicate Forge's rules. Instead, the event collector keeps
short-lived references bounded by the lifetime of the mana.
A change to Forge's object reuse or conversion behavior needs a new check
at that boundary. Manual payments split across prompts remain separate.

## Regression checks

`SacrificeManaPlanTest` and `TreasureTokenTest` cover split ownership and
later spending. `AutomaticManaPaymentTest` checks real and triggered taps
and fresh production, plus sacrifice before a discard prompt and reuse after
a cancelled cast. `CompanionSessionTest` exercises residual mana in
both directions between spells and companions.

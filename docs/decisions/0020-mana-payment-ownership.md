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
source that has already left play.

## Decision

Forge chooses the payment. Leyline attributes the observed events before
ordering them. Track production and spending separately.

```text
Before    sacrifice -> activation and payment
          cast      -> same activation and payment again

After     Forge events -> assign units to one producer per payment
                            +-> sacrifice sequence owns claimed units
                            +-> cast owns remaining units
          later spend  -> report use of pooled units
```

1. Match a self-sacrifice to a producing activation and its consuming cast
   by source lifetime, consumer card and root ability. Assign the matching
   payment positions to the sacrifice. Leave ambiguous pairs unclaimed.
2. Derive a tap from the producing ability's cost. A triggered producer can
   add mana as a different permanent taps.
3. For spell and companion payments, remember the Forge mana objects still
   in the pool from a reported batch and the source instance when known.
   Use reference identity to recognize a later spend. Preserve multiplicity
   by payment position because several units can share a reference.
   A fresh activation after untap produces a fresh batch.

## Consequences and alternatives

Deduplicating final rows by source would suppress a genuine second activation.
Counting mana by color would merge unrelated producers. Replaying a payment
plan would duplicate Forge's rules. Instead, the event collector keeps
short-lived references and checks pool membership when updating them.
A change to Forge's object reuse or conversion behavior needs a new check
at that boundary. Manual payments split across prompts remain separate.

## Regression checks

`SacrificeManaPlanTest` and `TreasureTokenTest` cover split ownership and
later spending. `AutomaticManaPaymentTest` checks real and triggered taps
and fresh production. `CompanionSessionTest` exercises residual mana in
both directions between spells and companions.

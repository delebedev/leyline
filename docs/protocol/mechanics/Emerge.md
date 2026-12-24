---
summary: "Emerge: an alternative cost that sacrifices a creature and reduces the cost by its mana value; the cast offer, its marker on the stack and the request that chooses the sacrifice."
entity: mechanic/Emerge
---
# Emerge

Emerge is an alternative cost: the player casts the spell by paying the
emerge cost and sacrificing a creature, and the cost is reduced by that
creature's mana value. It uses the alternative-cost [Cast](../actions/Cast.md)
offer and the `CastThroughAbility` branch of
[CastingTimeOption](../annotations/CastingTimeOption.md). The sacrifice is chosen
through a `Selection` row of
[CastingTimeOptionsReq](../prompts/CastingTimeOptionsReq.md).

## Rules grounding

"Emerge [cost]" lets the spell be cast by paying that cost and sacrificing a
creature rather than paying its mana cost, and reduces the total cost by the
sacrificed creature's mana value (CR 702.119a). "Emerge from [quality]"
sacrifices a permanent with that quality instead (CR 702.119b). The permanent
is chosen as the emerge cost is chosen and sacrificed as total costs are paid
(CR 702.119c).

## Surfaces

| Surface | Entity pages |
|---|---|
| Alternative-cost cast | [Cast](../actions/Cast.md), [CastingTimeOption](../annotations/CastingTimeOption.md) |
| Choice of the sacrifice | [CastingTimeOptionsReq](../prompts/CastingTimeOptionsReq.md), `Selection` family |
| Sacrifice | [ZoneTransfer](../annotations/ZoneTransfer.md) `Sacrifice` |

## Cast lifecycle

1. The card in the hand is offered as a `Cast` with the emerge ability in
   `alternativeGrpId`. Its `manaCost` entries are keyed by that ability and are
   already reduced by the sacrifice the offer assumes.
2. The card moves Hand to Stack with `CastSpell`. In the same GSM the spell
   gets a persistent `CastingTimeOption` row of `type` `13` with the emerge
   ability in `alternateCostGrpId`.
3. A `CastingTimeOptionsReq` with one required `Selection` row follows, whose
   `grpId` is the emerge ability and whose `selectNReq` lists the creatures
   that can be sacrificed. The caster chooses one before paying mana.

## Sibling shapes

Casualty and bargain are additional costs chosen through
[CastingTimeOptionsReq](../prompts/CastingTimeOptionsReq.md); emerge replaces
the mana cost. Exploit sacrifices during the resolution of a trigger, not as a
cost.

## Contract

- <a id="Emerge.offer"></a>**Emerge.offer.** *(provisional)* An emerge cast
  `MUST` be offered as a `Cast` with the emerge ability in `alternativeGrpId`
  and on its `manaCost` entries. This is grounded for a cast from the hand with
  one creature to sacrifice.
- <a id="Emerge.cast-marker"></a>**Emerge.cast-marker.** *(provisional)* The
  stack spell `MUST` carry a `CastingTimeOption` row of `type` `13` with the
  emerge ability in `alternateCostGrpId`. This is grounded for a cast from the
  hand.
- <a id="Emerge.sacrifice-choice"></a>**Emerge.sacrifice-choice.**
  *(provisional)* The permanent to sacrifice `MUST` be chosen through a
  required `Selection` row of `CastingTimeOptionsReq` before mana is paid. This is grounded
  for emerge with one creature to sacrifice.

## Open points

- With several creatures to choose from, which one's mana value reduces the
  offered `manaCost`?
- Which ability ID does "emerge from" use?

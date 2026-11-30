---
summary: "Beam me up: casting an instant or sorcery from the graveyard for its beam me up cost by returning a creature; the graveyard Cast offer, the return-cost PayCostsReq, the stack marker and the move to exile."
entity: mechanic/BeamMeUp
---
# Beam me up

Beam me up lets a player cast an instant or sorcery from their graveyard by
paying its beam me up cost and returning a creature they control to its
owner's hand; the spell is exiled when it leaves the stack. The protocol
carries it as an alternative-cost [Cast](../actions/Cast.md) offered from the
graveyard, a return-cost [PayCostsReq](../prompts/PayCostsReq.md), the
`CastThroughAbility` branch of
[CastingTimeOption](../annotations/CastingTimeOption.md), and a Stack to
Exile [ZoneTransfer](../annotations/ZoneTransfer.md) when the spell leaves the
stack.

## Rules grounding

Beam me up is an alternative cost: the card may be cast from its owner's
graveyard by paying the beam me up cost and returning a creature its caster
controls to its owner's hand rather than paying its mana cost, and a spell
whose beam me up cost was paid is exiled any time it would leave the stack
(CR 702.196a). A creature that can't be beamed up can't be returned to pay
the cost (CR 702.196b). Without a creature to return the cost cannot be paid,
so the cast is not offered.

## Surfaces

| Surface | Entity pages |
|---|---|
| Graveyard offer | [Cast](../actions/Cast.md) with the beam me up cost ability in `alternativeGrpId` |
| Creature to return | [PayCostsReq](../prompts/PayCostsReq.md) with prompt `1422` |
| Accepted cast | [UserActionTaken](../annotations/UserActionTaken.md), [ZoneTransfer](../annotations/ZoneTransfer.md) `CastSpell` and `Return` |
| Stack marker | [CastingTimeOption](../annotations/CastingTimeOption.md) `type` `13` |
| Leaving the stack | [ZoneTransfer](../annotations/ZoneTransfer.md) Stack to Exile |

Each card's beam me up cost is its own ability, with the keyword's base
ability `421` as its base. A card given beam me up by another object has no
such ability of its own. A card that has beam me up and is also given it can
be cast through either instance, each at its own cost.

## Cast lifecycle

1. With a creature to return and the mana to pay, the card in the graveyard
   is offered as a `Cast` whose `alternativeGrpId` is the card's beam me up
   cost ability. Its `manaCost` entries carry that ability's ID, and
   `alternativeSourceZcid` names the card.
2. When the client submits it, the card moves Graveyard to Stack with
   `CastSpell` under a new instance ID. The stack spell carries a
   `CastingTimeOption` row of `type` `13` with the beam me up cost ability in
   `alternateCostGrpId`.
3. Targets, if the spell has any, are chosen, and the mana part of the cost
   is paid through the ordinary payment.
4. A `PayCostsReq` with prompt `1422` and a `CardId` parameter naming the
   stack spell asks for the creature to return. It is an
   `EffectCostType_Select` request over the creatures the caster controls
   that can be beamed up, with `minSel` and `maxSel` both `1`. It is sent
   even when only one creature can be returned, since the player may still
   cancel the cast.
5. The GSM after the answer moves the chosen creature Battlefield to Hand
   with `category` `Return` and the stack spell as `affectorId`, and carries
   `UserActionTaken` with `actionType` `1` and the beam me up cost ability in
   `alternativeGrpId`.

## Leaving the stack

1. The spell's effect resolves, or the spell is countered.
2. The spell gets a new instance ID and moves Stack to Exile. The destination,
   not the category, carries the beam me up replacement.

## Sibling shapes

| Mechanic | Difference from beam me up |
|---|---|
| [Flashback](Flashback.md) | Same offer, stack marker and exile on leaving the stack, with no return cost. |
| [Sneak](Sneak.md) | Returns an unblocked attacker as part of an alternative cost, through prompt `8580`, and casts from the hand. |
| [Ninjutsu](Ninjutsu.md) | Returns an unblocked attacker for an activated ability of a card in the hand; nothing is cast. |

## Contract

- <a id="BeamMeUp.offer"></a>**BeamMeUp.offer.** *(provisional)* For a card
  with its own beam me up ability, the graveyard offer through that ability
  `MUST` be a `Cast` whose `alternativeGrpId` names that ability.
- <a id="BeamMeUp.cast-marker"></a>**BeamMeUp.cast-marker.** *(provisional)*
  For a spell cast through its card's own beam me up ability, the stack spell's
  `CastingTimeOption` row `MUST` have `type` `13` with that ability in
  `alternateCostGrpId`.
- <a id="BeamMeUp.return-prompt"></a>**BeamMeUp.return-prompt.**
  *(provisional)* The creature to return `MUST` be requested as an
  exact-count object-selection `PayCostsReq` with prompt `1422` and the
  stack spell's instance ID as its `CardId` parameter, including when only
  one creature can be returned.
- <a id="BeamMeUp.return-transfer"></a>**BeamMeUp.return-transfer.**
  *(provisional)* The returned creature `MUST` move Battlefield to Hand with
  `category` `Return` and the stack spell as `affectorId`.
- <a id="BeamMeUp.accepted"></a>**BeamMeUp.accepted.** *(provisional)* An
  accepted beam me up cast `MUST` be recorded by `UserActionTaken` with
  `actionType` `1` and the beam me up cost ability in `alternativeGrpId`.
- <a id="BeamMeUp.leave-exile"></a>**BeamMeUp.leave-exile.** *(provisional)*
  When a beam me up spell resolves or is countered, it `MUST` move Stack to
  Exile under a new instance ID.

## Open points

- Does the stack spell's `CastingTimeOption` carry `castAbilityGrpId`?
- Is the creature to return requested before or after the mana payment and
  the spell's targets?
- What do the offer and `CastingTimeOption` name for a card given beam me up
  by another object, such as Scotty, Miracle Worker: the granting ability,
  the keyword's base ability `421`, or something else?
- When a card has its own beam me up and another object also grants it, is
  it offered once or twice, and through which ability?
- What `category` does the move to exile carry when the spell resolves, and
  when it is countered?
- Do the offer and the accepted `UserActionTaken` also carry the beam me up
  cost ability in `abilityGrpId`?

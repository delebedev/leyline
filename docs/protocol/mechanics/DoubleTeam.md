---
summary: "Double team: an attack trigger that puts a copy of the card into its controller's hand and removes double team from both cards; the keyword ability and what is still open."
entity: mechanic/DoubleTeam
---
# Double team

Double team is a keyword on creature cards. When a nontoken creature with
double team attacks, its controller gets a duplicate of the card in hand, and
then both cards lose double team. The protocol carries the keyword as an
ability on the card object; the attack is declared through
[DeclareAttackersReq](../prompts/DeclareAttackersReq.md).

## Rules grounding

Double team is a digital-only mechanic with no Comprehensive Rules entry. The
trigger works once for each card, because both the creature and its duplicate
lose the keyword and keep it lost in every zone. A token with double team makes
no duplicate.

## Surfaces

| Surface | Entity pages |
|---|---|
| Keyword on the card | Keyword ability `253` in the card object's ability list |
| Attack trigger | [Ability](../object_types/Ability.md) on the stack |
| Duplicate in hand | A new card object in the controller's hand |
| Lost keyword | Not established; see [Open points](#open-points) |

The card carries `253` from the hand to the battlefield like any other keyword.

## Sibling shapes

| Mechanic | Difference from double team |
|---|---|
| [Mobilize](Mobilize.md) | Also triggers on attacking, and makes tokens on the battlefield that leave at the end step. |
| [Offspring](Offspring.md) | Makes a token copy on the battlefield when the creature enters. |

## Contract

- <a id="DoubleTeam.keyword"></a>**DoubleTeam.keyword.** *(provisional)* A card
  that has double team `MUST` list ability `253` on its card object. This is
  grounded for a card in the hand, on the stack and on the battlefield before
  it attacks.

## Open points

- Which rows bring the duplicate into the hand, and does a zone transfer name
  its source?
- Is the lost keyword shown by a
  [RemoveAbility](../annotations/RemoveAbility.md) row, by leaving `253` out of
  the card objects, or both?
- Does the duplicate have the original card's `grpId`?

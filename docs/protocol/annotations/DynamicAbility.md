---
summary: "DynamicAbility: the cost of a keyword another object gave a card, such as flashback on a graveyard card; the generated ability ID, its keyword and the cast that uses it."
entity: annotation/DynamicAbility
---
# DynamicAbility

## Meaning

Some effects give a card a keyword whose cost depends on the card, such as
"each instant card in your graveyard has flashback; its flashback cost is
equal to its mana cost". No printed ability has that keyword at that cost, so
the server generates an ability ID for it. `DynamicAbility` is the persistent
row that tells the client what the generated ID stands for: its keyword and
its cost.

## Rules grounding

An effect that gives a card a keyword with a cost states that cost (CR 702.34a
for flashback, CR 702.196a for beam me up). A card can have several instances
of such a keyword at once, its own and a given one, and its owner may use
either.

## Fields

| Field | Role |
|---|---|
| `affectorId` | `4294967295`, no object. The granting object is on the paired `AddAbility` row. |
| `affectedIds` | The one card that has the generated ability. |
| `grpid` | The generated ability ID. |
| `base_grpid` | The keyword's base ability: `35` for flashback, `421` for beam me up. |
| `cost` | The mana cost as a symbol string, such as `{o2oB}`. |
| `action_cost_string` | `0`. |

## Identity model

Generated IDs start at `1000001` and count up within the match, one per card
and grant: two cards given beam me up by the same permanent have two IDs and
two rows, each with its own cost. An ID is not a card-database ability and
means nothing without its row.

The same ID appears in every place that names the ability:

| Place | Field |
|---|---|
| The card object | An entry in its ability list |
| [AddAbility](AddAbility.md) | `grpid`; the row names the granting object in `affectorId` and lists all the cards it gives the keyword to |
| [Cast](../actions/Cast.md) offer | `abilityGrpId`, `alternativeGrpId` and `abilityGrpId` on each `manaCost` entry |
| [CastingTimeOption](CastingTimeOption.md) | `alternateCostGrpId` and `castAbilityGrpId` |
| [UserActionTaken](UserActionTaken.md) | `abilityGrpId` and `alternativeGrpId` |

## Lifecycle

1. The GSM in which the card gains the keyword adds the ID to the card object
   and carries the `AddAbility` row and the `DynamicAbility` row.
2. While the cast is legal, the card is offered as a `Cast` through the
   generated ID, at the row's cost. When a permanent grants the keyword, the
   offer can name that permanent in `sourceId`.
3. When the player casts the card, the stack spell's `CastingTimeOption` row
   has `type` `13` and the generated ID.
4. The `AddAbility` row retires when the grant ends or the card is cast. The
   `DynamicAbility` row can stay after it; it describes the ID and does not
   say that the card still has the ability.

## Sibling shapes

A keyword without a cost of its own, such as flying, is given by `AddAbility`
alone with the keyword's ordinary ability ID. A printed flashback or beam me
up cost is a card-database ability and has no `DynamicAbility` row.

## Contract

- <a id="DynamicAbility.row"></a>**DynamicAbility.row.** When an effect gives a
  card flashback or beam me up, the server `MUST` publish a persistent
  `DynamicAbility` row whose `affectedIds` is that card and whose `grpid` is
  the generated ability in the card object's ability list.
- <a id="DynamicAbility.base"></a>**DynamicAbility.base.** `base_grpid` `MUST`
  be the keyword's base ability: `35` for flashback and `421` for beam me up.
- <a id="DynamicAbility.cost"></a>**DynamicAbility.cost.** `cost` `MUST` be the
  mana cost of the given keyword.
- <a id="DynamicAbility.per-card"></a>**DynamicAbility.per-card.**
  *(provisional)* When one permanent gives beam me up to several cards, each
  card `MUST` have its own `grpid` and its own row.
- <a id="DynamicAbility.offer"></a>**DynamicAbility.offer.** The `Cast` offer
  through a given flashback or beam me up `MUST` carry the generated ID in
  both `abilityGrpId` and `alternativeGrpId`.
- <a id="DynamicAbility.cast-marker"></a>**DynamicAbility.cast-marker.** The
  stack spell cast through a given flashback or beam me up `MUST` have a
  `CastingTimeOption` row of `type` `13` with the generated ID in
  `alternateCostGrpId` and `castAbilityGrpId`.

## Open points

- When a card has its own flashback and is given another, is it offered twice,
  once per ability ID?
- What does a value other than `0` in `action_cost_string` mean?
- When does the row retire?
- Which other keywords with a cost use this row when an effect gives them?

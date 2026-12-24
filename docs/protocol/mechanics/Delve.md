---
summary: "Delve: exiling graveyard cards to pay a spell's generic mana; the full mana request, the card selection that follows when mana falls short, and the payment rows."
entity: mechanic/Delve
---
# Delve

Delve lets a player exile cards from their graveyard to pay for generic mana
in a spell's cost. The [Cast](../actions/Cast.md) offer shows the full cost;
the exile is chosen while paying, through an object-selection
[PayCostsReq](../prompts/PayCostsReq.md), and each exiled card is recorded as
one mana.

## Rules grounding

Delve means "For each generic mana in this spell's total cost, you may exile a
card from your graveyard rather than pay that mana" (CR 702.66a). It is not an
additional or alternative cost and applies after the total cost is determined
(CR 702.66b).

## Surfaces

| Surface | Entity pages |
|---|---|
| Offer | [Cast](../actions/Cast.md), with no delve reduction in `manaCost` |
| Mana payment | [PayCostsReq](../prompts/PayCostsReq.md), mana-payment family |
| Card selection | [PayCostsReq](../prompts/PayCostsReq.md), object-selection family |
| Exile | [ZoneTransfer](../annotations/ZoneTransfer.md) Graveyard to Exile, `category` `Exile` |
| Payment | `ManaPaid` with `substitution_grpid` `67` |

## Payment lifecycle

1. The spell moves to the stack. A mana-payment `PayCostsReq` with prompt `11`
   asks for the full cost, with `allowCancel` `Abort`.
2. When the client pays with an automatic solution that leaves generic mana
   owed, the GSM taps those lands, writes their `ManaPaid` rows and creates an
   ability instance with ability `315`, whose source is in the graveyard zone.
3. In the same `gameStateId` an object-selection `PayCostsReq` with prompt
   `23` names that ability in `CardId`. `ids` are the graveyard cards, each
   with weight `1`; `minSel` is `1` and `maxSel` is the generic mana still
   owed. It carries `allowCancel` `Abort` and `allowUndo`.
4. The next GSM moves each chosen card Graveyard to Exile under a new instance
   ID, with the spell as `affectorId`, and deletes the ability instance. Each
   card then has a `ManaPaid` row whose `affectorId` is its graveyard instance
   ID, with `color` `7` and `substitution_grpid` `67`.
5. `UserActionTaken` records the ability with `actionType` `12`, then the spell
   with `actionType` `1`.

Cancelling at either request takes the whole cast back: the lands untap and no
card is exiled.

## Sibling shapes

[Convoke](Convoke.md) and [Improvise](Improvise.md) offer their substitutes as
steps of the mana payment itself. [Escape](Escape.md) also exiles graveyard
cards through an object selection, but for a fixed number.

## Contract

Delve adds no statement of its own. Its selection follows
[PayCostsReq.select-shape](../prompts/PayCostsReq.md#PayCostsReq.select-shape)
and
[PayCostsReq.effect-cancel](../prompts/PayCostsReq.md#PayCostsReq.effect-cancel).

## Open points

- When some generic mana is still owed after a selection smaller than
  `maxSel`, which request follows?
- How does a player who can pay the whole cost with mana choose to delve?

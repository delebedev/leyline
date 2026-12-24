---
summary: "Intensity designation: the number a card with starting intensity carries through every zone, and the row that raises it."
entity: designation/Intensity
---
# Intensity

## Meaning

Intensity is a number on a card with "starting intensity". The card's text uses
it, and an effect that makes the card intensify raises it. The number belongs
to the card for the rest of the game, whatever zone it goes to.

## Rules grounding

Intensity is a digital-only mechanic with no Comprehensive Rules entry. The
starting value is printed on the card. "Intensify" adds one, or the amount the
effect names. An effect can make the card itself intensify, or every card with
a given name that a player owns.

## State

| Field | Role |
|---|---|
| `DesignationType` | `12`. |
| `affectorId` | The card. |
| `affectedIds` | The same card. |
| `value` | The card's intensity. |

The persistent `Designation` row holds the current value. A transient
`GainDesignation` row with the same fields and the new `value` marks each
increase.

## Lifecycle

1. A card with starting intensity `1` or more has its row as soon as the card
   is visible to the player, for example when it is drawn.
2. When the card changes zone it gets a new instance ID, and a new persistent
   row names that ID with the same value.
3. When the card intensifies, the resolution GSM carries `GainDesignation` with
   the new value, and the persistent row has that value from then on.
4. A spell that intensifies as it resolves goes to the graveyard with the raised
   value on its new instance ID.

A card with starting intensity `0` has no row until it first intensifies.

## Sibling shapes

[PlayerSpeed](PlayerSpeed.md) is also a designation with a `value`, on a seat.
[Counter](../annotations/Counter.md) rows also hold a number on a card, but
counters leave with the permanent; intensity stays with the card.

## Contract

- <a id="Intensity.persistent"></a>**Intensity.persistent.** A visible card
  whose intensity is `1` or more `MUST` have a persistent `Designation` row
  with `DesignationType` `12`, the card's current instance ID in `affectorId`
  and `affectedIds`, and its intensity in `value`.
- <a id="Intensity.gain"></a>**Intensity.gain.** When a card intensifies, the
  GSM `MUST` carry a transient `GainDesignation` with `DesignationType` `12`
  and the new intensity in `value`.
- <a id="Intensity.zone-change"></a>**Intensity.zone-change.** When a card with
  intensity changes zone, the persistent row for its new instance ID `MUST`
  have the value the card had before the move.

## Open points

- When an effect makes every card with a name intensify, which of them, in
  hidden zones, have a gain row?
- Does a player see the intensity of an opponent's card before it is revealed?

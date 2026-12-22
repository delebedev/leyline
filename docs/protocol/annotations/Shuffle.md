---
summary: "Shuffle annotation: a library shuffle renames every card in that library; OldIds and NewIds are unpaired lists, cards that entered the library before the shuffle or are drawn after it, and the GSM that carries it."
entity: annotation/Shuffle
---
# Shuffle

## Meaning

Shuffling a library (CR 701.24) randomizes its order, so no instance ID
known before the shuffle may keep pointing at a card after it. `Shuffle`
renames every card in the shuffled library at once: each ID before the
shuffle is retired, and the library lists fresh IDs that carry no identity.

## Rules grounding

A card put into a library and then shuffled there loses the position its
owner saw it take. An effect that searches, shuffles and then puts a card on
top (CR 701.24b) moves that card after the shuffle; it is not part of the
shuffle.

## Variants

Transient only. One row per shuffle; a library shuffled twice in one GSM
carries two rows, in shuffle order.

## Fields

| Field | Role |
|---|---|
| `affectorId` | The instance that caused the shuffle, such as the resolving spell, or `0`. |
| `affectedIds` | The seat whose library was shuffled. |
| `OldIds` | The library's instance IDs before the shuffle, in an order unrelated to `NewIds`. |
| `NewIds` | The library's instance IDs after the shuffle, top card first. The library zone lists them in this order, without the cards drawn since. |

## Identity model

`OldIds` and `NewIds` are instance IDs of library cards. The lists have the
same length but are not pairs: a position in one says nothing about the same
position in the other. A card that entered the library before the shuffle appears in
`OldIds` under the ID its arrival used.

## Lifecycle

1. A card enters the library: `ObjectIdChanged` and `ZoneTransfer` give it
   an instance ID, listed in the library zone at its arrival position.
2. In the next GSM, `Shuffle` retires every library ID, the arrival's
   included, and the library zone lists `NewIds`. The arrival's object is
   deleted through `diffDeletedInstanceIds`.

A shuffle with no arrival is step 2 alone.

An effect that shuffles and then draws moves cards out of the shuffled
library. The first `NewIds` are the cards on top; each draw renames one of them
and moves it to the hand. A permanent that shuffles itself in and is drawn back
therefore makes two moves: one into the library under its arrival ID, and one
to the hand from a `NewIds` entry.

The client also accepts both steps in one GSM, the `Shuffle` after the
arrival with the arrival ID in `OldIds`: across shuffle-in, library return
and search shuffles it keeps the same library count, shows no stuck or
phantom card and raises no error.

## Sibling shapes

[ObjectIdChanged](ObjectIdChanged.md) renames one object and moves the old ID
to Limbo; `Shuffle` renames a whole library and leaves no Limbo entry.

## Contract

- <a id="Shuffle.library-lists-remaining"></a>**Shuffle.library-lists-remaining.**
  `OldIds` and `NewIds` `MUST` have the same length and share no ID. The
  shuffled library zone in the same GSM `MUST` list, in order, the `NewIds` of
  that library's last `Shuffle` in the GSM, except those that a later
  `ObjectIdChanged` in the GSM renames for a move out of the library. A later
  `Shuffle` of the same library in the GSM `MUST` follow the earlier one and
  have in its `OldIds` every earlier `NewIds` entry still in the library.
- <a id="Shuffle.arrival-retired"></a>**Shuffle.arrival-retired.**
  A card that entered the library before the shuffle `MUST` have its arrival
  ID in the `OldIds` of the first `Shuffle` after its arrival, and no ID in
  any `NewIds` `MUST` carry that card's identity.
- <a id="Shuffle.unpaired"></a>**Shuffle.unpaired.**
  The order of `OldIds` `MUST NOT` tell which card received which entry of
  `NewIds`.
- <a id="Shuffle.redraw"></a>**Shuffle.redraw.**
  A card drawn after the shuffle in the same resolution `MUST` be renamed from
  an entry of that shuffle's `NewIds`, and its `ObjectIdChanged` and
  `ZoneTransfer` `MUST` follow the `Shuffle`. A card that entered the library
  before the shuffle and is drawn after it `MUST` have a `ZoneTransfer` for each
  of the two moves.
- <a id="Shuffle.separate-gsm"></a>**Shuffle.separate-gsm.**
  A card's arrival in a library and the `Shuffle` that retires its arrival ID
  `MUST` be carried in consecutive GSMs, the arrival first.

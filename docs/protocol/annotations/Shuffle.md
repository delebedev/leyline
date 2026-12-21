---
summary: "Shuffle annotation: a library shuffle renames every card in that library; OldIds and NewIds pairing, cards that entered the library before the shuffle, and the GSM that carries it."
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
| `OldIds` | The library's instance IDs before the shuffle. |
| `NewIds` | The library's instance IDs after the shuffle, in the order the library zone lists them. |

## Identity model

`OldIds` and `NewIds` are instance IDs of library cards; the two lists pair
by position only as a rename table, not as a card mapping the viewer may
follow. A card that entered the library before the shuffle appears in
`OldIds` under the ID its arrival used.

## Lifecycle

1. A card enters the library: `ObjectIdChanged` and `ZoneTransfer` give it
   an instance ID, listed in the library zone at its arrival position.
2. In the next GSM, `Shuffle` retires every library ID, the arrival's
   included, and the library zone lists `NewIds`. The arrival's object is
   deleted through `diffDeletedInstanceIds`.

A shuffle with no arrival is step 2 alone.

## Sibling shapes

[ObjectIdChanged](ObjectIdChanged.md) renames one object and moves the old ID
to Limbo; `Shuffle` renames a whole library and leaves no Limbo entry.

## Contract

- <a id="Shuffle.rename"></a>**Shuffle.rename.**
  `OldIds` and `NewIds` `MUST` have the same length and share no ID, and the
  shuffled library zone in the same GSM `MUST` list exactly the `NewIds` of
  that library's last `Shuffle` in the GSM. A later `Shuffle` of the same
  library in the GSM `MUST` take the earlier one's `NewIds` as its `OldIds`
  and follow it.
- <a id="Shuffle.arrival-retired"></a>**Shuffle.arrival-retired.**
  A card that entered the library before the shuffle `MUST` have its arrival
  ID in the `OldIds` of the first `Shuffle` after its arrival, and no ID in
  any `NewIds` `MUST` carry that card's identity.
- <a id="Shuffle.separate-gsm"></a>**Shuffle.separate-gsm.**
  A card's arrival in a library and the `Shuffle` that retires its arrival ID
  `MUST` be carried in consecutive GSMs, the arrival first.

## Open points

- Settled: the client accepts an arrival and the `Shuffle` that retires its
  ID in one GSM, with the arrival ID in `OldIds`. Across shuffle-in, library
  return and search shuffles it keeps the same library count, shows no stuck
  or phantom card and raises no error, as it does for consecutive GSMs.
  [Shuffle.separate-gsm](#Shuffle.separate-gsm) stays the reference shape.

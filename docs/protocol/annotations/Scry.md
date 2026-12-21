---
summary: "Scry annotation: the result of a scry, with the cards kept on top and put on the bottom; a surveil has no Scry row."
entity: annotation/Scry
---
# Scry

## Meaning

`Scry` reports a finished scry (CR 701.22): which of the looked-at cards the
player kept on top of the library and which went to the bottom. The client
announces the result from this row.

## Variants

Transient only. One row per finished scry, in the GSM that carries the
scry's [MultistepEffectComplete](MultistepEffectStarted.md) row (SubCategory
15).

## Fields

| Field | Role |
|---|---|
| `affectorId` | The resolving object that scried. |
| `affectedIds` | The looked-at cards. |
| `topIds` | The cards kept on top, in library order. |
| `bottomIds` | The cards put on the bottom; present without values when none. |

## Sibling shapes

A surveil (CR 701.25) uses the same [GroupReq](../prompts/GroupReq.md) shape
with `Surveil` context, but its result is not a `Scry` row: the completion is
a `MultistepEffectComplete` with SubCategory 11, and a card put into the
graveyard moves with a [ZoneTransfer](ZoneTransfer.md) of category `Surveil`.
A surveil that keeps every card on top adds no result row at all.

## Contract

- <a id="Scry.surveil-rows"></a>**Scry.surveil-rows.** A surveil's
  result `MUST` be carried only by a `ZoneTransfer` of category `Surveil`
  for each card put into the graveyard and by `MultistepEffectComplete`
  with SubCategory 11. A surveil that keeps every card on top `MUST` add no
  row for the surveil besides `MultistepEffectComplete`; rows from the
  resolving ability's other effects still appear.
- <a id="Scry.scry-only"></a>**Scry.scry-only.** A `Scry` annotation `MUST`
  report only a scry. A surveil `MUST NOT` produce a `Scry` row, whichever
  destinations the player chose.

## Open points

- Does the Arena client show a surveil in its game log, and from which row?
  The stream carries nothing more than the rows above.

---
summary: "ObjectsSelected annotation: persistent marker that a seat's selection for a resolving effect took effect; which selections get it, its fields, its lifetime, and what is not known about its affector and row count."
entity: annotation/ObjectsSelected
---
# ObjectsSelected

## Meaning

`ObjectsSelected` marks that a seat made a selection for an effect while the
effect resolves: the cards found by a library search, a permanent chosen to
sacrifice, cards chosen to put back or discard, or the permanent kept under
the legend rule. It does not carry the selected values; see
[ChoiceResult](ChoiceResult.md) for the row that does.

## Variants

Persistent only. One shape; the fields below vary with the selection.

## Fields

| Field | Role |
|---|---|
| `affectorId` | Either the resolving stack object (a spell or an ability instance) or an ID that no game object, request or other annotation refers to. See Open points. |
| `affectedIds` | One entry per selected item: `0` for a card chosen from a hidden zone such as the library, or the instance ID a chosen card had before it moved. Never a seat. |
| `playerId` | The seat that made the selection. The only detail. |

## Which selections get a row

- A library search that finds cards, most often putting lands onto the
  battlefield. A search that finds nothing gets no row.
- A choice of a permanent to sacrifice made while the effect resolves.
- Choices made with `SelectNReq` during resolution, such as cards to put back
  or to discard.
- The legend-rule choice of which permanent to keep.

## Lifecycle

1. The row is created in the GSM where the selection takes effect: the GSM
   carrying the selected card's `ZoneTransfer`, or the `ChoiceResult` for a
   choice of a permanent.
2. The row is not updated while it lives.
3. The row is deleted through `diffDeletedPersistentAnnotationIds` in the GSM
   carrying the effect's `ResolutionComplete`. After a library search, that
   GSM also carries the `Shuffle`.

A fetch ability that searches for one basic land: in the GSM where the land
moves from the library to the battlefield, rows with `affectedIds` `[0]` and
`playerId` the searching seat appear; they are deleted in the GSM with the
ability's `ResolutionComplete` and `Shuffle`.

## Contract

- <a id="ObjectsSelected.persistent"></a>**ObjectsSelected.persistent.**
  `ObjectsSelected` `MUST` be carried in `persistentAnnotations`.
- <a id="ObjectsSelected.player"></a>**ObjectsSelected.player.**
  The row `MUST` carry exactly one detail, `playerId`, naming the seat that
  made the selection.
- <a id="ObjectsSelected.affected"></a>**ObjectsSelected.affected.**
  Each `affectedIds` entry `MUST` be `0` or a card's instance ID, and
  `MUST NOT` be a seat ID.
- <a id="ObjectsSelected.lifecycle"></a>**ObjectsSelected.lifecycle.**
  The row `MUST` be created in the GSM where the selection takes effect,
  `MUST NOT` be updated, and `MUST` be deleted in the GSM carrying the
  effect's `ResolutionComplete`.
- <a id="ObjectsSelected.found"></a>**ObjectsSelected.found.**
  A library search that finds no card `MUST NOT` produce a row.

## Open points

- Which effect allocates `affectorId`. Some rows use the resolving stack
  object; others use an ID from a per-game series starting at `9000` that
  nothing else refers to and that has gaps between rows; the legend-rule row
  uses a third kind of ID. What decides between them is unknown.
- How many rows a selection produces. One search for one card usually
  produces two rows with identical content and consecutive `9000`-series
  affectors; Cycle of Renewal (sacrifice a land, then search for up to two
  basic lands) produces four. What sets the count is unknown.
- When `affectedIds` names a card instead of `0`. A `9000`-series row can
  name the land Cycle of Renewal sacrificed rather than the cards its search
  found, so the entry does not simply track the selection that moved cards.

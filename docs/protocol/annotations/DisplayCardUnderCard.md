---
summary: "DisplayCardUnderCard: persistent display of a linked card, including the temporary return marker for exile with a duration."
entity: annotation/DisplayCardUnderCard
---
# DisplayCardUnderCard

## Meaning

`DisplayCardUnderCard` is a persistent relation between a card displayed
under another object and the object that holds it. It describes the visual
link for an exiling effect or imprint.

## Fields

| Field | Role |
|---|---|
| `affectorId` | The host object that holds the card. A delayed effect may use a trigger holder. |
| `affectedIds` | The current instance ID of the displayed card. |
| `Disable` | Display flag. An active display carries `0`. |
| `TemporaryZoneTransfer` | Int32 `1` for an exile with a tracked return. Omitted for a display without that return. |

## Lifecycle

The row appears when the card becomes linked to its host. A delayed effect
can hold the row through the transition from its holder to its stack
ability. An exile can carry a temporary marker visually linked to the source
permanent when its delayed return has no holder. The row retires when its
display relationship ends.

## Contract

- <a id="DisplayCardUnderCard.temporary-return"></a>**DisplayCardUnderCard.temporary-return.**
  A displayed exile that ends when its host leaves the battlefield, or that a
  delayed trigger is set to return, `MUST` carry `TemporaryZoneTransfer` as
  Int32 `1`.
- <a id="DisplayCardUnderCard.separate-return"></a>**DisplayCardUnderCard.separate-return.**
  An exile with no duration whose return is a separate leaves-the-battlefield
  ability, as on Leonin Relic-Warder, `MUST NOT` carry
  `TemporaryZoneTransfer`.
- <a id="DisplayCardUnderCard.imprint"></a>**DisplayCardUnderCard.imprint.**
  An imprint display `MUST NOT` carry `TemporaryZoneTransfer`.

## Open points

- What does a nonzero `Disable` value indicate?

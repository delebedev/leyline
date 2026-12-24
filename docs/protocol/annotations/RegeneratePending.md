---
summary: "RegeneratePending annotation: persistent marker for a regeneration shield on a permanent; creation at resolution, and removal when used or at end of turn."
entity: annotation/RegeneratePending
---
# RegeneratePending

## Meaning

A resolved regeneration ability protects a permanent: the next time it would be
destroyed this turn, it is regenerated instead (CR 701.19). `RegeneratePending`
marks a permanent that has such a shield.

## Variants

Persistent only, never combined with another type. It has no details.

## Fields

| Field | Role |
|---|---|
| `affectorId`, `affectedIds` | The protected permanent, in both. |

## Lifecycle

1. The regeneration ability resolves. The row appears in that GSM, with an `id`
   between those of `ResolutionStart` and `ResolutionComplete`.
2. When the shield is used, the GSM with the
   [PermanentRegenerated](PermanentRegenerated.md) row deletes it.
3. An unused shield is deleted in the first GSM of the next turn.

## Contract

These statements are grounded for a permanent that regenerates itself, with one
shield.

- <a id="RegeneratePending.persistent"></a>**RegeneratePending.persistent.**
  *(provisional)* While a permanent has a regeneration shield,
  `persistentAnnotations` `MUST` hold a `RegeneratePending` row for it with no
  details.
- <a id="RegeneratePending.retires"></a>**RegeneratePending.retires.**
  *(provisional)* The row `MUST` be deleted in the GSM where the shield is used,
  and otherwise in the first GSM of the next turn.

## Open points

- Does a second shield on the same permanent get a row of its own?
- When another permanent's ability grants the shield, what does `affectorId`
  name?

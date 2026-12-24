---
summary: "DieRoll annotation: transient result of one die rolled during a resolution; natural and final result, number of faces and ignored rolls."
entity: annotation/DieRoll
---
# DieRoll

## Meaning

Some effects roll a die and act on the number (CR 706). `DieRoll` publishes
the roll in the GSM where the effect resolves. It is not the roll that decides
who chooses the starting player; that one is `DieRollResultsResp`, described
in [ChooseStartingPlayerReq](../prompts/ChooseStartingPlayerReq.md).

## Variants

Transient only, never combined with another type. One row per die.

## Fields

| Field | Role |
|---|---|
| `affectorId` | The resolving spell or ability that rolled the die. |
| `affectedIds` | The seat of the player who rolled, as a one-element list. |
| `Faces` | The number of faces, as an Int32: `20` for a d20. |
| `NaturalResult` | The number the die showed, as an Int32, before any modifier (CR 706.2). |
| `Result` | The number the effect uses, as an Int32. It equals `NaturalResult` when nothing modifies the roll. |
| `Ignored` | The string `"FALSE"` for a roll that counts. |

## Lifecycle

1. [ResolutionStart](ResolutionStart.md) for the spell or ability.
2. The rows of anything the effect does before the roll.
3. `DieRoll`.
4. The rows of the outcome, such as a [DamageDealt](DamageDealt.md).
5. [ResolutionComplete](ResolutionComplete.md) for the spell or ability.

The row lasts for its GSM only. No prompt asks for the roll.

## Sibling shapes

[CoinFlip](CoinFlip.md) reports a coin with an outcome code. A die roll
carries the number itself, and what the number means is left to the rows of
the outcome.

## Contract

- <a id="DieRoll.transient"></a>**DieRoll.transient.** `DieRoll` `MUST` be
  carried in `annotations`, with exactly one seat in `affectedIds`.
- <a id="DieRoll.values"></a>**DieRoll.values.** The row `MUST` carry `Faces`,
  `NaturalResult` and `Result` as Int32 values.
- <a id="DieRoll.within-resolution"></a>**DieRoll.within-resolution.** The row
  `MUST` follow the `ResolutionStart` of the spell or ability named by its
  `affectorId`, and precede the rows of the roll's outcome and the
  `ResolutionComplete`, in the same GSM.

## Open points

- For a roll with advantage, does the lower die have its own row with
  `Ignored` `"TRUE"`?
- Does a modifier added to the roll change only `Result`?

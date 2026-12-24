---
summary: "LoopCount: which pass a repeating effect is on, for spells and abilities that say to repeat a process."
entity: annotation/LoopCount
---
# LoopCount

## Meaning

`LoopCount` is a persistent annotation on a resolving spell or ability that
says to repeat a process a number of times, such as "then repeat this process
X more times". It tells the client which pass is being carried out.

## Fields

| Field | Role |
|---|---|
| `affectorId`, `affectedIds` | The resolving spell or ability, on both sides. |
| `LoopCount` | The number of the pass, from `1`. |
| `LoopLimit` | The number of extra passes, X in "X more times". `0` when the process is done once. |

The last pass therefore has `LoopCount` equal to `LoopLimit` plus one.

## Lifecycle

1. The first pass starts with
   [ResolutionStart](ResolutionStart.md) and adds the row with `LoopCount` `1`.
2. Each further pass has its own `ResolutionStart` for the same stack object
   and updates `LoopCount` on the same row.
3. When a pass asks the player something, the GSM with that pass's count comes
   before the request. Passes that ask nothing can share one GSM, which then
   shows only the last count.
4. `ResolutionComplete` follows the last pass.

The row is published even when the process is done only once.

## Sibling shapes

[MultistepEffectStarted](MultistepEffectStarted.md) brackets one step of an
effect and does not count.

## Contract

- <a id="LoopCount.row"></a>**LoopCount.row.** *(provisional)* A resolving
  spell or ability that repeats a process X more times `MUST` have a persistent
  `LoopCount` row naming it in `affectorId` and `affectedIds`, including when X
  is `0`.
- <a id="LoopCount.limit"></a>**LoopCount.limit.** *(provisional)* For "repeat
  this process X more times", `LoopLimit` `MUST` be X.
- <a id="LoopCount.count"></a>**LoopCount.count.** *(provisional)* When a pass
  asks the player something, the GSM before that request `MUST` carry that
  pass's number in `LoopCount`, counted from `1`.
- <a id="LoopCount.resolution-start"></a>**LoopCount.resolution-start.**
  *(provisional)* Each pass `MUST` have its own `ResolutionStart` for the
  resolving spell or ability.

## Open points

- When does the row retire?
- What is `LoopLimit` for a process repeated until something happens?

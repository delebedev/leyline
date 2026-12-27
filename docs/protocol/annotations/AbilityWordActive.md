---
summary: "AbilityWordActive annotation: named condition or count tracked for a card, such as Raid, Threshold or a collect-evidence count; AbilityWordName vocabulary, value and threshold, affector domains, rails and updates."
entity: annotation/AbilityWordActive
---
# AbilityWordActive

## Meaning

Ability words such as raid, threshold or delirium have no rules meaning of
their own (CR 207.2c); they label a condition that the card's ability checks.
The client highlights a card when such a condition is met and can show the
count it depends on. `AbilityWordActive` carries that condition for a card,
under a name and, for counted conditions, with the current value and the
target.

The name is an open vocabulary. Besides printed ability words it includes
bookkeeping names for counts and conditions, such as
`CollectEvidenceCount`, `NumberOfCreaturesYouControl`,
`LifeGainedThisTurn` or `StationLevelThreshold`.

## Variants

Persistent for tracked conditions; transient for a few one-time markers.

| Shape | Keys | Example |
|---|---|---|
| Label | `AbilityWordName` only | `Raid`, `Morbid`, `Infusion` |
| Count | `value`, often `AbilityGrpId` | `LifeGainedThisTurn` |
| Count with target | `value`, `threshold`, often `AbilityGrpId` | `Threshold` with target `7`, `CollectEvidenceCount` |
| Specialized | Name-specific keys such as `colors`, `types`, `for-mode`, `isActive`, `activeAbilities` | `Delirium` with `types` |
| Transient marker | `AbilityWordName`, on `annotations` | `Convoke` as a convoked spell is cast |

## Fields

| Field | Role |
|---|---|
| `affectorId` | A seat or an object, fixed per name; see Identity model. |
| `affectedIds` | The cards the condition is shown on; usually one. |
| `AbilityWordName` | The condition's name, as a string. |
| `value` | The current count. |
| `threshold` | The count at which the condition is met. Present only with `value`. |
| `AbilityGrpId` | The ability definition that checks the condition, not an instance. |
| `types` | `Delirium` only: the card types found among cards in the controller's graveyard, as `CardType` values. Absent while `value` is `0`. |
| other keys | Inputs whose meaning depends on the name. |

## Identity model

Each name uses one `affectorId` domain. Conditions about a player's turn or
board, such as `Raid`, `Morbid`, `Infusion`, `Delirium` and `Metalcraft`,
name the seat of the player they are evaluated for. Counts kept for a card,
such as `Threshold`, `LifeGainedThisTurn` and `CollectEvidenceCount`, name
the affected card itself. `affectedIds` holds instance IDs; `AbilityGrpId` is an
ability definition.

### Counts on a permanent

A permanent can show more than one quantity for a single ability. For
example, Betor, Ancestor's Voice uses both life gained and life lost this
turn. Each quantity has its own row. Both rows identify the same ability.
A zero count is meaningful.

| Name | Quantity used by the ability |
|---|---|
| `LifeGainedThisTurn`, `LifeLostThisTurn` | Life the controller gained or lost this turn, counted separately |
| `TimesDescendedThisTurn` | Times the controller descended this turn |
| `NumberOfColorlessPermanents` | Colorless permanents the controller controls |
| `NumberOfHalflingsYouControl` | Halflings the controller controls |
| `NumberOfLegendaryEnchantmentsYouControl` | Legendary enchantments the controller controls |

For the controller's end-step abilities on Betor and The Mycotyrant, the
rows appear during that player's turn and retire as the next player takes
a turn. An ability on the stack can have a separate row of its own.

## Lifecycle

1. A persistent row appears when the condition becomes relevant to a card.
2. When the count changes, the row is republished under the same `id` with
   the new `value`. `CollectEvidenceCount` rows are an exception: they are
   often deleted and reissued under a new `id`, with or without a change of
   `value`.
3. The row is deleted when the condition stops being relevant to the card,
   or ends with the card's instance ID.

A transient row appears only in the GSM of its event.

## Sibling shapes

`AbilityWordActive` never changes what an ability does; the rules engine
evaluates the condition itself. [Qualification](Qualification.md) and
[AddAbility](AddAbility.md) carry rules state that applies to objects.

## Contract

- <a id="AbilityWordActive.name"></a>**AbilityWordActive.name.**
  Every row `MUST` carry `AbilityWordName` as a string detail.
- <a id="AbilityWordActive.threshold-with-value"></a>**AbilityWordActive.threshold-with-value.**
  A row that carries `threshold` `MUST` also carry `value`.
- <a id="AbilityWordActive.update-in-place"></a>**AbilityWordActive.update-in-place.**
  For names other than `CollectEvidenceCount`, a change of `value` for one
  card and name `MUST` republish the existing persistent row under the same
  `id`.
- <a id="AbilityWordActive.affector-by-name"></a>**AbilityWordActive.affector-by-name.**
  *(provisional)* Rows named `Raid`, `Morbid`, `Infusion`, `Delirium` or
  `Metalcraft` `MUST` carry a seat as `affectorId`. Rows named `Threshold`,
  `LifeGainedThisTurn` or `CollectEvidenceCount` `MUST` carry the affected
  card as `affectorId`.
- <a id="AbilityWordActive.one-row-per-seat"></a>**AbilityWordActive.one-row-per-seat.**
  *(provisional)* For `Raid`, `Morbid`, `Infusion`, `Delirium` and
  `Metalcraft`, at most one row per name and seat `MUST` be live, and its
  `affectedIds` `MUST` list every card the condition is shown on.
- <a id="AbilityWordActive.seat-no-grpid"></a>**AbilityWordActive.seat-no-grpid.**
  *(provisional)* Rows named `Raid`, `Morbid`, `Infusion`, `Delirium` or
  `Metalcraft` `MUST NOT` carry `AbilityGrpId`.

- <a id="AbilityWordActive.delirium-types"></a>**AbilityWordActive.delirium-types.**
  A `Delirium` row whose `value` is nonzero `MUST` carry `types`, listing
  each card type found among cards in the controller's graveyard exactly
  once, so that its length equals `value`. A row whose `value` is `0`
  `MUST NOT` carry `types`.

- <a id="AbilityWordActive.permanent-count"></a>**AbilityWordActive.permanent-count.**
  *(provisional)* A [permanent count](#counts-on-a-permanent) on the battlefield
  `MUST` name the current permanent instance as both `affectorId` and the sole
  `affectedIds` entry. It `MUST` carry the ability definition in `AbilityGrpId`
  and the integer `value`, including zero, without a `threshold`.

## Open points

- In what order does `types` list the card types? Types seen so far follow
  the order they reached the graveyard; the order within one card with
  several types is unknown.

- What selects the transient rail for a name?
- Why are `CollectEvidenceCount` rows reissued under new IDs?
- Which card-named rows carry `AbilityGrpId`, whether any other seat-named
  row does, and which printed ability words have no row?
- What do `ValueOfX` and the specialized keys encode?

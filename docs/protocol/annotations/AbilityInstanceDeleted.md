---
summary: "AbilityInstanceDeleted annotation: an ability instance ended; identities matched to its AbilityInstanceCreated and placement on each branch."
entity: annotation/AbilityInstanceDeleted
---
# AbilityInstanceDeleted

## Meaning

`AbilityInstanceDeleted` closes the lifecycle that
[AbilityInstanceCreated](AbilityInstanceCreated.md) opened: the ability
instance resolved, was countered, or otherwise ceased to exist.

## Variants

One transient row per retired instance, on the same two branches as
`AbilityInstanceCreated`:

- **Stack branch.** The row appears in the GSM where the ability leaves the
  stack, normally after its `ResolutionComplete`. A temporary artifact
  animation can repeat it when the animation ends.
- **Mana-ability branch.** The row normally appears in the same GSM as the
  `AbilityInstanceCreated`, after the `ManaPaid` it funded. An instance
  published in the Pending zone is deleted in a later GSM.

## Fields

| Field | Role |
|---|---|
| `affectorId` | The ability's source object, the same object the `AbilityInstanceCreated` named. |
| `affectedIds` | The retired ability instance, as a one-element list. |
| details | None. |

## Identity model

The pair `(affectorId, affectedIds)` repeats the pair from the matching
`AbilityInstanceCreated`. A source that changed instance ID between the two
rows is still named by its ID at creation.

## Lifecycle

See [AbilityInstanceCreated](AbilityInstanceCreated.md#lifecycle) for both
branch sequences.

## Contract

- <a id="AbilityInstanceDeleted.no-details"></a>**AbilityInstanceDeleted.no-details.**
  An `AbilityInstanceDeleted` row `MUST NOT` carry detail keys.
- <a id="AbilityInstanceDeleted.matches-created"></a>**AbilityInstanceDeleted.matches-created.**
  A row `MUST` carry exactly one ID in `affectedIds`. When the receiving seat
  saw an `AbilityInstanceCreated` for that instance, in the same GSM or an
  earlier one, the row's `affectorId` `MUST` equal the `affectorId` of the
  most recent such row.
- <a id="AbilityInstanceDeleted.after-resolution"></a>**AbilityInstanceDeleted.after-resolution.**
  When the ability resolves, its `ResolutionComplete` `MUST` precede the
  `AbilityInstanceDeleted` for the same instance.
- <a id="AbilityInstanceDeleted.temporary-artifact-animation"></a>**AbilityInstanceDeleted.temporary-artifact-animation.**
  *(provisional)* When an activated ability's animation expires at end of turn
  or when its source untaps, the retirement GSM `MUST` repeat
  `AbilityInstanceDeleted` for the original activation if the source and target
  stay on the battlefield and the animation gave the target only the card
  types Artifact and Creature.

## Open points

- A few rows name an instance for which the receiving seat saw no
  `AbilityInstanceCreated`. Which instances are those?
- Which rows accompany the deletion of an ability that is countered or removed
  from the stack without resolving?

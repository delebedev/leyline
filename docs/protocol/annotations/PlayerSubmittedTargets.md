---
summary: "PlayerSubmittedTargets annotation: a seat finished choosing targets for a stack object; fields, the GSM that carries it, and the object it must name."
entity: annotation/PlayerSubmittedTargets
---
# PlayerSubmittedTargets

## Meaning

A spell or ability with targets has them chosen as it is put on the stack
(CR 601.2c, CR 602.2b). `PlayerSubmittedTargets` reports that the seat
finished that choice for one stack object. The client ends the targeting
presentation it began for `PlayerSelectingTargets` and reads the
object it names to show the submission.

## Variants

One transient row per submission. The type has no persistent branch and no
detail keys.

## Fields

| Field | Role |
|---|---|
| `affectorId` | The seat that chose the targets. |
| `affectedIds` | The stack object whose targets were submitted: a spell's stack ID or an ability instance. |
| `details` | None. |

## Identity model

`affectorId` is a seat number and `affectedIds` an instance ID; see
[identity and zones](../model/identity-and-zones.md). The object named in
`affectedIds` is the same object the GSM's [TargetSpec](TargetSpec.md) rows
name as their `affectorId`.

## Lifecycle

1. A GSM carries `PlayerSelectingTargets` for the stack object and a
   [SelectTargetsReq](../prompts/SelectTargetsReq.md) follows.
2. The seat submits its targets.
3. The next GSM carries `PlayerSubmittedTargets` for the stack object, with
   one persistent `TargetSpec` per submitted group. The client resolves the
   named object in the state that GSM produces, after its deletions and zone
   changes are applied.

A cast that is abandoned after its targets were submitted, for example
because its cost cannot be paid, returns the card to its zone and ends the
stack object. The GSM that ends it carries no `PlayerSubmittedTargets` for
it.

## Sibling shapes

`TargetSpec` carries the chosen targets; this row carries none. An entity
choice sent through `SelectTargetsReq` without targeting carries neither row.

## Contract

- <a id="PlayerSubmittedTargets.object-held"></a>**PlayerSubmittedTargets.object-held.**
  *(provisional)* The object a `PlayerSubmittedTargets` row names in
  `affectedIds` `MUST` exist for the recipient once the GSM is applied: it is
  not listed in that GSM's `diffDeletedInstanceIds`, and a zone other than
  Limbo lists it.

## Open points

- Does a submission for an ability instance on the mana-ability branch carry
  this row?
- Where does the row sit relative to the other rows of its GSM when the GSM
  also activates mana abilities?

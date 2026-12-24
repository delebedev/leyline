---
summary: "Extort: a cast trigger with an optional {W/B} payment that drains each opponent; the trigger, the declinable payment and the life change."
entity: mechanic/Extort
---
# Extort

Extort is a triggered ability that fires whenever its controller casts a
spell and offers an optional payment. If it is paid, each opponent loses one
life and the controller gains the life lost. The trigger travels as an
ordinary triggered [Ability](../object_types/Ability.md) with the shared
ability `102`, the payment as a declinable
[PayCostsReq](../prompts/PayCostsReq.md) while it resolves.

## Rules grounding

Extort means "Whenever you cast a spell, you may pay {W/B}. If you do, each
opponent loses 1 life and you gain life equal to the total life lost this
way" (CR 702.101a). Each instance triggers separately (CR 702.101b).

## Surfaces

| Surface | Entity pages |
|---|---|
| Cast trigger | [Ability](../object_types/Ability.md), [AbilityInstanceCreated](../annotations/AbilityInstanceCreated.md), [TriggeringObject](../annotations/TriggeringObject.md) |
| Optional payment | [PayCostsReq](../prompts/PayCostsReq.md), mana-payment family |
| Life change | `ModifiedLife` |

## Trigger lifecycle

1. The extort permanent's controller casts a spell. The extort ability is
   created with `AbilityInstanceCreated` in the GSM of the cast, after the
   cast's `UserActionTaken`, with a persistent `TriggeringObject` row whose
   `affectedIds` name the spell.
2. As the trigger resolves, its controller receives a mana-payment
   `PayCostsReq` with prompt `11`, `Cost` `o(W/B)` and `allowCancel`
   `Continue`. Its one `manaCost` entry carries `ManaColor_White` and
   `ManaColor_Black`, and the trigger's instance as `objectId`.
3. If it is paid, one GSM carries the mana ability's rows with `ManaPaid`
   naming the trigger, `ModifiedLife` `-1` for the opponent, `ModifiedLife`
   `1` for the controller, `ResolutionComplete` and `AbilityInstanceDeleted`.
4. If it is declined, the trigger completes with no payment and no life change.

## Sibling shapes

Other "you may pay" triggers share the shape of the payment decision. Extort
differs only in being triggered by the controller's own cast.

## Contract

Extort adds no statement of its own. Its payment follows
[PayCostsReq.resolving-optional](../prompts/PayCostsReq.md#PayCostsReq.resolving-optional)
and
[PayCostsReq.continue-decline](../prompts/PayCostsReq.md#PayCostsReq.continue-decline).

## Open points

- With several opponents, does each have its own `ModifiedLife` row, and is
  the controller's gain one row?

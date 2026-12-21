---
summary: "PredictedDirectDamage annotation: persistent, self-affecting row that shows how much damage a variable-damage spell or ability on the stack will deal; which abilities get it, its value and its lifetime."
entity: annotation/PredictedDirectDamage
---
# PredictedDirectDamage

## Meaning

Some damage spells and abilities deal an amount that is not printed on the
card: "damage equal to its power", "X damage, where X is…", "4 damage instead
if…". `PredictedDirectDamage` publishes the amount such an object will deal,
for display on the stack, while the object is on the stack.

## Variants

Persistent only. One shape for spells and for triggered or activated
abilities; the stack object is a spell's stack ID or an ability instance.

## Fields

| Field | Role |
|---|---|
| `affectorId` | The stack object that will deal the damage. |
| `affectedIds` | One entry, equal to `affectorId`. |
| `value` | The predicted amount, an `Int32`. It can be `0`, negative, or larger than any target's toughness. |

## Which objects get a row

The client card database marks the abilities whose stack objects get a row:
an ability row with `NumericAid` `1`. For a spell, the mark sits on the card's
spell-effect ability; for a triggered or activated ability, on that ability.

Spells that always deal a printed amount, such as Shock or Lightning Strike,
are not marked and get no row. Variable amounts are marked: Galvanic Blast
(metalcraft), Burst Lightning (kicker), Rumbling Rockslide (lands you
control), Heartfire Immolator's sacrifice ability (its power), Thunderdrum
Soloist's trigger.

## Lifecycle

1. The row is created in the GSM where its object finishes being put on the
   stack: for a targeted spell, the GSM carrying `PlayerSubmittedTargets`; for
   a spell that waits on a mana payment, the GSM after the payment; for a
   trigger, the GSM where the trigger goes on the stack, targeted or not.
2. `value` is fixed when the row is created. It already reflects choices and
   conditions made while casting, such as kicker (a kicked Burst Lightning
   predicts `4`). It is not updated while the object waits on the stack.
3. The row is deleted through `diffDeletedPersistentAnnotationIds` when its
   object leaves the stack: normally in the GSM carrying the object's
   `ResolutionComplete`, or in the GSM where the object is countered.

Galvanic Blast cast with three artifacts in play, targeting the opponent:
one row with `affectorId` and `affectedIds` both the Blast's stack ID and
`value` `4`, deleted in the GSM where the Blast resolves.

## Contract

- <a id="PredictedDirectDamage.persistent"></a>**PredictedDirectDamage.persistent.**
  `PredictedDirectDamage` `MUST` be carried in `persistentAnnotations`.
- <a id="PredictedDirectDamage.self-affecting"></a>**PredictedDirectDamage.self-affecting.**
  `affectorId` `MUST` be the stack object, and `affectedIds` `MUST` hold
  exactly that one ID.
- <a id="PredictedDirectDamage.marked-abilities"></a>**PredictedDirectDamage.marked-abilities.**
  A stack object `MUST` have a row only when its ability is marked with
  `NumericAid` `1` in the client card database; an unmarked damage spell
  `MUST NOT` have one.
- <a id="PredictedDirectDamage.value"></a>**PredictedDirectDamage.value.**
  `value` `MUST` be the amount the object's damage effect would deal as
  computed when the row is created, including casting choices and
  conditions, and `MUST NOT` change while the row lives.
- <a id="PredictedDirectDamage.lifecycle"></a>**PredictedDirectDamage.lifecycle.**
  The row `MUST` be created once its object is on the stack and `MUST` be
  deleted when the object leaves the stack, in the GSM of its
  `ResolutionComplete` when it resolves.

## Open points

- In a few cases the row is deleted while its object stays on the stack, as
  another object joins the stack, and is published again under a new `id`
  with the same `value`. What triggers the re-issue is unknown.
- Because `value` is fixed at creation, it can disagree with the damage
  actually dealt when the amount changes before resolution (a predicted `2`
  that dealt `4`). Whether the row is ever refreshed is unknown.
- A marked spell has been seen without a row (Slash of Light, once), and an
  ability with another `NumericAid` value (`118`, Combustion Technique) gets
  none. What other values mean is unknown.
- When a marked object's damage effect is not the first damage effect in its
  ability, which one the row predicts is unknown.

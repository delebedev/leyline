---
summary: "ActivateMana action: activating a mana ability; offer fields, color choice within one ability, the accepted action and the stackless annotation bracket."
entity: action/Activate_Mana
---
# Activate_Mana

## Meaning and object model

`ActivateMana` activates a mana ability. It is separate from `Activate`
because mana abilities do not use the stack (CR 605.3b): the source's cost,
the produced mana and any payment it feeds are reported directly in the
state around the action. The activation gets an ability instance ID for its
annotations. Usually it has no [Ability](../object_types/Ability.md) object;
some activations project one in the Pending zone until the activation
completes (see [Activate_Mana.bracket](#Activate_Mana.bracket)).

`instanceId` names the source permanent; `abilityGrpId` names the mana
ability. One action row is one ability choice. A source with several mana
abilities has several rows; one ability that can make several colors has one
row with a color choice.

## Offer

| Field | Role |
|---|---|
| `actionType` | `ActivateMana`. |
| `instanceId` | The source permanent. |
| `abilityGrpId` | The mana ability's definition. |
| `grpId` | The source's definition, when present. |
| `facetId` | Usually the source's `instanceId`. |
| `uniqueAbilityId` | The matching row of the source's `uniqueAbilities`, when present. |
| `manaCost` | The activation cost of a mana ability that costs mana. |
| `maxActivations` | The per-turn activation limit for a limited-use offer, such as Vivi Ornitier’s mana ability. |
| `isBatchable` | Whether the client may batch this activation with others. False when the ability's cost includes mana; tap, sacrifice, life and other non-mana costs leave it batchable. |
| `manaPaymentOptions` | One option per mana the ability can make. |
| `manaSelections` | The color menu for an ability that makes one of several colors. |

A land with two basic land types has two independent mana abilities. For
example, Lush Portico offers white (`1001`) and green (`1005`) on the same
source. Each offer can omit `uniqueAbilityId` even when both abilities
appear on the object. A single ability with a color choice instead adds a
payment option per color and one selection:

```text
instanceId   = <source>
abilityGrpId = <mana ability>
manaPaymentOptions
  [0] mana = [{ color = Black, srcInstanceId = <source>, abilityGrpId = <ability> }]
  [1] mana = [{ color = Green, srcInstanceId = <source>, abilityGrpId = <ability> }]
manaSelections
  instanceId = <source>, abilityGrpId = <ability>, selectionCount = 1,
  validationType = NonRepeatable
  options
    [0] selectedColor = Black, mana = [{ color = Black, count = 1 }]
    [1] selectedColor = Green, mana = [{ color = Green, count = 1 }]
```

An ability that makes several mana of one chosen color, such as Gilded Lotus's
"add three mana of any one color", keeps the color menu and carries the whole
amount on every color: each payment option's mana and each selection option's
mana have `count` 3.

```text
manaPaymentOptions
  [0] mana = [{ color = Blue, count = 3 }]
  [1] mana = [{ color = Red, count = 3 }]
manaSelections
  selectionCount = 1, validationType = NonRepeatable
  options
    [0] selectedColor = Blue, mana = [{ color = Blue, count = 3 }]
    [1] selectedColor = Red, mana = [{ color = Red, count = 3 }]
```

An auto-tap action that taps such a source, or a source that makes several
mana of one fixed color such as `{C}{C}`, states everything the activation
makes as one mana entry with that `count`, even when the cost uses only part
of it.

An ability that makes several mana at once, such as `{G}{G}` or a Signet's
`{W}{B}`, is not a color choice. Its one payment option lists every mana it
makes, with a count per color, and its selection has one option carrying the
same mana, with no `selectedColor` and no `selectionCount`. The two-color
`{W}{B}` shape below is *(provisional)*: it follows the same-color and
combined-option shapes, and no native sample of a fixed two-color ability has
been seen yet.

```text
manaPaymentOptions
  [0] mana = [{ color = White, count = 1 }, { color = Black, count = 1 }]
manaSelections
  instanceId = <source>, abilityGrpId = <ability>
  options
    [0] mana = [{ color = White, count = 1 }, { color = Black, count = 1 }]
```

## Lifecycle

1. The client submits a `PerformActionResp` carrying an `ActivateMana` action
   of the offered row. There is no separate selected-color field: the chosen
   color is the one payment option left in `manaPaymentOptions`. The
   response may still carry the whole `manaSelections` menu.
2. The server reports an activation whose mana pays for something as one
   bracket, in this order:
   - `AbilityInstanceCreated`, with the source as `affectorId` and the
     activation's ability instance ID in `affectedIds`;
   - the cost's state changes, such as `TappedUntappedPermanent` for a tap,
     and the `ObjectIdChanged` and `ZoneTransfer` (category `Sacrifice`) of
     a permanent other than the source that the cost sacrifices, each with the activation's ability
     instance as `affectorId`;
   - `UserActionTaken` with `actionType` `4`;
   - `ManaPaid`, when a payment in progress consumes the mana at once;
   - `AbilityInstanceDeleted` for the activation's ability instance.

   When the activation's `Ability` object waits in Pending, the same rows are
   split across GSMs and `AbilityInstanceDeleted` arrives in a later one.
   The order of `UserActionTaken` and `AbilityInstanceDeleted` for an
   activation that only floats mana is an open point.
3. Mana that is not consumed at once appears in the player's `manaPool` as a
   `ManaInfo` with the source's instance ID, color, ability, count and mana
   ID.

## Sibling shapes

| Shape | Meaning |
|---|---|
| One row, one color | A basic land or another fixed-color source. |
| One row, several color options | One mana ability that makes one of several colors. |
| One row, one option with several mana | One mana ability that makes all of that mana at once. |
| One row, color options with `count` above 1 | One mana ability that makes several mana of one chosen color. |
| Several rows on one source | The source has several mana abilities. |
| `FloatMana` | A request-rail affordance; the mana itself still comes from `ActivateMana`. |
| `Activate` | A non-mana activated ability, which uses the stack. |

"A dual land has two `ActivateMana` rows" is true only when the card has two
mana abilities; it is not how a multi-color ability is offered.

## Contract

- <a id="Activate_Mana.offer-identity"></a>**Activate_Mana.offer-identity.**
  Every `ActivateMana` offer `MUST` carry the source's `instanceId` and the
  mana ability's `abilityGrpId`.
- <a id="Activate_Mana.occurrence-row"></a>**Activate_Mana.occurrence-row.**
  An offer's `uniqueAbilityId`, when present, `MUST` name a row in the
  source's `uniqueAbilities` whose `grpId` is the offer's `abilityGrpId`.
- <a id="Activate_Mana.color-in-option"></a>**Activate_Mana.color-in-option.**
  When a submitted `ActivateMana` action's `manaPaymentOptions` name exactly
  one color, the server `MUST` read that color as the player's choice, even
  if `manaSelections` still lists several.
- <a id="Activate_Mana.chosen-color-count"></a>**Activate_Mana.chosen-color-count.**
  An `ActivateMana` offer for an ability that makes N mana of one chosen color
  `MUST` give every color's payment option and selection option a `count` of
  N.
- <a id="Activate_Mana.bracket"></a>**Activate_Mana.bracket.** An accepted
  activation whose mana pays for a spell or cost `MUST` be reported, in
  order, by `AbilityInstanceCreated` from the source, the cost's state
  changes, `UserActionTaken` with `actionType` `4` naming the activation's
  ability instance, and `AbilityInstanceDeleted` for that instance. When the
  activation has an `Ability` object waiting in Pending, the rows are split
  across GSMs, and `UserActionTaken` still comes before
  `AbilityInstanceDeleted`.
- <a id="Activate_Mana.cost-sacrifice"></a>**Activate_Mana.cost-sacrifice.**
  When a mana ability's cost sacrifices a permanent other than its source, that permanent's
  `ObjectIdChanged` and `ZoneTransfer` with category `Sacrifice` `MUST` lie
  inside the activation's bracket, after `AbilityInstanceCreated` and before
  `UserActionTaken`, with the activation's ability instance as `affectorId`.
- <a id="Activate_Mana.batchable-mana-cost"></a>**Activate_Mana.batchable-mana-cost.**
  An `ActivateMana` offer for a mana ability whose cost includes mana
  `MUST NOT` set `isBatchable`.
- <a id="Activate_Mana.paid"></a>**Activate_Mana.paid.** When the mana pays
  for a spell being cast, a `ManaPaid` row with the source as `affectorId`
  and the spell as `affectedIds` `MUST` appear before the activation's
  `AbilityInstanceDeleted`.

## Open points

- When an activation's mana pays for nothing and only floats, does
  `AbilityInstanceDeleted` come before `UserActionTaken`? One such
  activation has shown that order.
- Is a Pending activation's ability instance always deleted, and in which
  GSM?
- Does every `FloatMana` decision end in one of the `ActivateMana` rows?
- Is an `ActivateMana` offer whose source is outside the battlefield, such as
  a card in a hand or graveyard, batchable?
- Is `isBatchable` false for any other mana ability with no mana in its cost?
- Is `manaSelections` sent for an ability that makes one fixed color?

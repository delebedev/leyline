---
summary: "Ability game object: an activated or triggered ability on the Stack or in Pending; definition, parent and source identities, and lifecycle."
entity: object_type/Ability
---
# Ability

An `Ability` is an activated or triggered ability given its own object while
it waits on the Stack or in Pending. It keeps separate links to the ability's
definition and to the object it came from.

## Object model

| Field | Role |
|---|---|
| `instanceId` | One ability lifetime. |
| `grpId` | The ability's definition. |
| `parentId` | The instance of the object the ability came from. |
| `objectSourceGrpId` | The source card's definition, used for display and attribution. |
| `zoneId` | Stack or Pending. |

`grpId`, `parentId` and `objectSourceGrpId` are three identity domains. The
parent instance can leave or be replaced while the ability is still live; the
source definition does not stand in for the parent relationship.

The object carries nothing else of its source: none of the source card's
types, colors, power or toughness, `name`, `overlayGrpId` or ability rows.
The client reads the ability's text and the source's look from the two
definitions. An ability object can still list ability rows of its own in
`uniqueAbilities` (see [ResolutionStart.grpid](../annotations/ResolutionStart.md#ResolutionStart.grpid)).

## Zone and visibility

Ability objects are public and live on the Stack or in Pending; their ID is a
member of that zone while the ability is live. The source can be in any zone,
or already in Limbo. Its zone at the time is reported by the
`AbilityInstanceCreated` row, not by the ability object.

## Lifecycle

1. `AbilityInstanceCreated` names the new ability's ID in `affectedIds` and
   its source in `affectorId`; for a trigger tracked by a
   [TriggerHolder](TriggerHolder.md), the affector can be the holder.
2. An `Ability` object with that ID appears on the Stack or in Pending.
3. Prompts and persistent annotations may use the ability's ID as their
   source or affector while it is live.
4. `ResolutionStart` and `ResolutionComplete` bracket its resolution.
5. `AbilityInstanceDeleted` and `diffDeletedInstanceIds` retire the ability
   and its object.

For a permanent's own entry trigger, use the battlefield instance after
`ObjectIdChanged` for `parentId` and for the affector of both creation and
deletion. An activation that sacrifices its source keeps the battlefield
instance it was activated from. A separate permanent triggering on the entry
keeps its own identity. [TriggeringObject](../annotations/TriggeringObject.md)
identifies what caused the trigger and can differ from the parent.

A mana ability does not use the stack (CR 605.3b). Its
`AbilityInstanceCreated` and `AbilityInstanceDeleted` rows still bracket the
activation, and normally no `Ability` object exists for it. A few activations
do produce one, always in Pending.

## Sibling shapes

[TriggerHolder](TriggerHolder.md) represents a delayed or recurring trigger
before and between live abilities. One holder can outlive several short-lived
`Ability` objects and can hand persistent annotations over to one when it
fires.

## Contract

- <a id="Ability.zone"></a>**Ability.zone.** An `Ability` object `MUST` be
  `Public` and `MUST` be a member of the Stack or the Pending zone.
- <a id="Ability.created"></a>**Ability.created.** An
  `AbilityInstanceCreated` row that names an `Ability` object's instance ID in
  `affectedIds` `MUST` appear in the GSM where that object first appears, with
  `affectorId` naming the source object or the trigger's `TriggerHolder`.
- <a id="Ability.definition"></a>**Ability.definition.** An `Ability`
  object's `grpId` `MUST` be the ability's definition; the source card's
  definition belongs in `objectSourceGrpId`.
- <a id="Ability.identity-only"></a>**Ability.identity-only.** An `Ability`
  object `MUST NOT` carry the source card's characteristics, `name`,
  `overlayGrpId` or the source card's `uniqueAbilities` entries.
- <a id="Ability.parent"></a>**Ability.parent.** An `Ability` object `MUST`
  carry `parentId` naming the instance of the object it came from.
- <a id="Ability.mana-no-object"></a>**Ability.mana-no-object.** A mana
  ability's activation `MUST NOT` put an `Ability` object on the Stack. Any
  `Ability` object it produces `MUST` be in Pending.

## Open points

- A triggered ability occasionally reaches the Stack with no
  `AbilityInstanceCreated` row at all. Which triggers do that?
- Which mana activations produce an `Ability` object in Pending?

- Which ability families wait in Pending, and for how long?
- Which instance does a delayed trigger name if its source leaves and
  returns before it fires?
- What do `parentId`, `grpId` and `objectSourceGrpId` name on a trigger whose
  source is a player-level effect with no card, such as the initiative's
  venture when a player takes it? A speed trigger names its designation's
  `TriggerHolder` ([PlayerSpeed.stack-source](../designations/PlayerSpeed.md#PlayerSpeed.stack-source));
  whether the initiative uses a holder of the same kind is unknown.

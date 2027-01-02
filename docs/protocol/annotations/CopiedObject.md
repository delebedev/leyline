---
summary: "CopiedObject annotation: persistent copy effect on a permanent; copyFromGrpid and overlayGrpId, layered-effect fields, identities and retirement through LayeredEffectDestroyed."
entity: annotation/CopiedObject
---
# CopiedObject

## Meaning

A copy effect makes a permanent take on the copiable values of another card
(CR 707.2) while it remains the same object. `CopiedObject` publishes such an
effect as a layered effect on the permanent. The object keeps its instance ID
and its own `grpId`; the card it now looks like is its `overlayGrpId`.

## Rules grounding

Copy effects apply in layer 1 (CR 613.1a), before every other continuous
effect.

## Variants

Persistent only, typed `CopiedObject` and `LayeredEffect`, with
`LayeredEffectType` `CopyObject`. A copy made by a resolving ability carries
`sourceAbilityGRPID`. Omni-Changeling's own entry replacement has a system
affector and no ability definition. `Duration` can be present on a timed copy.

## Fields

| Field | Role |
|---|---|
| `affectorId` | The source of the copy effect: the permanent whose ability makes the copy, the affected permanent itself, or a system value such as `4294967293` when no object is the source. |
| `affectedIds` | The permanent that becomes a copy. |
| `copyFromGrpid` | The card definition the permanent copies. |
| `LayeredEffectType` | `CopyObject`, as a string. |
| `sourceAbilityGRPID` | When present, the ability definition that created the copy effect. |
| `Duration` | When present, an integer describing the effect's duration; see Open points. |
| `effect_id` | The effect identity introduced by [LayeredEffectCreated](LayeredEffectCreated.md). |

## Identity model

Five identities meet here: the source permanent, the affected permanent,
the copied card definition, the source ability definition and the effect
identity. The affected object's `grpId` stays its own card; its
`overlayGrpId` equals `copyFromGrpid` while the effect applies.

## Lifecycle

1. The copy effect begins: `LayeredEffectCreated` introduces the identity,
   the row appears and the permanent is published with `overlayGrpId`, in one
   GSM. For Omni-Changeling this is its first Battlefield state. For
   Deepfathom Echo and Secret Invasion it is the trigger's resolution.
2. The row stays while the copy effect applies.
3. When the effect ends, `LayeredEffectDestroyed` names the identity and the
   row is deleted.

## Sibling shapes

[ObjectIdChanged](ObjectIdChanged.md) relates two instance IDs of one card
across a zone change; a copy keeps one instance ID and changes what it looks
like. A token created as a copy is a new object and is not described by this
row.

## Contract

- <a id="CopiedObject.layered"></a>**CopiedObject.layered.**
  `CopiedObject` `MUST` be carried in `persistentAnnotations`, typed also
  `LayeredEffect`, with `effect_id`, `copyFromGrpid` and `LayeredEffectType`
  `CopyObject`.
- <a id="CopiedObject.overlay"></a>**CopiedObject.overlay.**
  While the row is the only live `CopiedObject` row naming its affected
  object, that object's `overlayGrpId` `MUST` equal `copyFromGrpid`.
- <a id="CopiedObject.effect-introduced"></a>**CopiedObject.effect-introduced.**
  When the row first appears on an object that was already public in the
  previous GSM, its `effect_id` `MUST` be an identity that a
  `LayeredEffectCreated` introduced in the same GSM or an earlier one. An
  object hidden from the receiving seat is not covered; see
  [LayeredEffectCreated](LayeredEffectCreated.md#open-points).
- <a id="CopiedObject.entry-birth"></a>**CopiedObject.entry-birth.**
  *(provisional)* When Omni-Changeling enters as a copy, the GSM that first
  publishes it on the Battlefield `MUST` carry its `CopiedObject` row.
- <a id="CopiedObject.entry-affector"></a>**CopiedObject.entry-affector.**
  *(provisional)* For Omni-Changeling's entry copy, the row's `affectorId`
  `MUST` be the system value `4294967293`, also used by its `LayeredEffectCreated`.
- <a id="CopiedObject.entry-without-ability"></a>**CopiedObject.entry-without-ability.**
  *(provisional)* For Omni-Changeling's entry copy, the row `MUST NOT` carry
  `sourceAbilityGRPID`.
- <a id="CopiedObject.trigger-affector"></a>**CopiedObject.trigger-affector.**
  *(provisional)* For a copy from Deepfathom Echo's or Secret Invasion's
  trigger, the row's `affectorId` `MUST` name the trigger's source permanent
  (Echo or the Aura), not the card it copies.
- <a id="CopiedObject.trigger-ability"></a>**CopiedObject.trigger-ability.**
  *(provisional)* For these two triggered copies, `sourceAbilityGRPID` `MUST`
  name the trigger's ability definition.
- <a id="CopiedObject.trigger-creation-affector"></a>**CopiedObject.trigger-creation-affector.**
  *(provisional)* For these two triggered copies, `LayeredEffectCreated`
  `MUST` name the resolving trigger's stack instance as `affectorId`.
- <a id="CopiedObject.ends-with-destroyed"></a>**CopiedObject.ends-with-destroyed.**
  *(provisional)* When the copy effect ends, the GSM that deletes the row
  `MUST` carry `LayeredEffectDestroyed` for its `effect_id`.

## Open points

- What does `Duration` encode?
- When two copy effects apply to one object at once, are both rows live, and
  which `copyFromGrpid` does `overlayGrpId` follow?
- Do entry copies granted by another permanent use the same system affector?
- Which affector does a copy from a resolving instant or sorcery use?

---
summary: "ControllerChanged annotation: transient control change, ongoing control layer, and the use of the resolving spell or ability as its source."
entity: annotation/ControllerChanged
---
# ControllerChanged

## Meaning

`ControllerChanged` announces that a permanent changed controllers or describes
the continuous effect that controls it. The permanent's `controllerSeatId`
carries the result.

## Rules grounding

Control-changing effects apply in layer 2 (CR 613.1b). The duration of a
control-changing effect from a spell or an ability follows CR 611.2.

## Variants

| Placement | Types | Role |
|---|---|---|
| Transient | `ControllerChanged` | Announces the change of controller. |
| Persistent | `ControllerChanged`, `LayeredEffect` | Describes the control layer while it is in force. |

## Fields

| Field | Role |
|---|---|
| `affectorId` | The object the effect comes from. A spell-based temporary control effect uses the spell's stack instance. |
| `affectedIds` | The objects whose control the effect modifies. |
| `effect_id` | The persistent row's control-layer identity. |
| `sourceAbilityGRPID` | Ability definition, for a persistent row created by a resolving ability. |
| `controller` | Controller seat on the controller detail branch. |

## Lifecycle

1. A resolving temporary-control spell introduces a layer identity in
   [LayeredEffectCreated](LayeredEffectCreated.md). The same GSM contains the
   control-change announcement and standing layer. Independent layers, such as
   granted haste, have their own identities.
2. Control stays visible in the permanent's state and in the standing layer.
   The layer keeps the spell instance from resolution as its source after the
   spell has left the stack.
3. When the temporary control of a permanent ends on the battlefield,
   `LayeredEffectDestroyed` names the layer and the spell that created it.
   The persistent row is deleted.

## Contract

- <a id="ControllerChanged.temporary-spell-source"></a>**ControllerChanged.temporary-spell-source.**
  *(provisional)* When a spell temporarily changes control of a permanent
  until end of turn, the creation, transient control change and persistent
  control layer `MUST` name the resolving spell's stack instance.
- <a id="ControllerChanged.temporary-spell-retirement"></a>**ControllerChanged.temporary-spell-retirement.**
  *(provisional)* When the effect of a spell giving control until end of turn
  ends and the permanent returns to its previous controller on the battlefield,
  the GSM that deletes the standing row `MUST` carry `LayeredEffectDestroyed`
  for its identity with the same spell instance as affector.

## Open points

- What selects the `controller` detail branch?
- What does the temporary control row publish when another control effect
  applies to the same permanent before it ends?
- When a control Aura or triggered ability begins applying while a temporary
  effect already gives its controller the same permanent, does a new standing
  row appear? Its creation, source identity and resolution placement remain open.

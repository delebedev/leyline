---
summary: "Activate action: activating a non-mana ability from any zone; offer fields and the source identity every offer carries."
entity: action/Activate
---
# Activate

## Meaning and object model

`Activate` activates a non-mana activated ability (CR 602). The source may be
a permanent, or a card in a hand (Cycling, Channel), a graveyard (Unearth,
Embalm, Eternalize) or another zone that allows the ability. An accepted
activation puts an [Ability](../object_types/Ability.md) object on the stack.
Mana abilities use [Activate_Mana](Activate_Mana.md).

`instanceId` names the source; `abilityGrpId` names the ability. One action
row is one ability of one source.

## Offer

| Field | Role |
|---|---|
| `actionType` | `Activate`. |
| `instanceId` | The source. |
| `grpId` | The source's definition. |
| `facetId` | The source's `instanceId`. |
| `abilityGrpId` | The activated ability's definition. |
| `uniqueAbilityId` | The matching row of the source's `uniqueAbilities`. |
| `shouldStop` | `true` on most offers; absent on some (see Open points). |
| `manaCost` | The activation's mana cost, when it has one. |
| `targets` | The legal targets, when the ability targets. |
| `autoTapSolution` | A payment the client can apply, when the cost is payable from the seat's sources. |
| `maxActivations` | The per-turn activation limit for a limited-use offer. |

A card in a hand or graveyard carries the same source fields as a permanent:

```text
actionType       = Activate
instanceId       = <card in hand>
grpId            = <card>
facetId          = <card in hand>
abilityGrpId     = <Cycling ability>
uniqueAbilityId  = <row>
shouldStop       = true
manaCost         = [{ color = [White], count = 1, abilityGrpId = <Cycling ability> }]
```

## Contract

- <a id="Activate.source-identity"></a>**Activate.source-identity.**
  An `Activate` offer whose source is on the battlefield, in a hand or in a
  graveyard `MUST` carry the source's `grpId`, and `facetId` equal to its
  `instanceId`.

- <a id="Activate.should-stop-default"></a>**Activate.should-stop-default.**
  *(provisional)* Grounded for offers on the battlefield and in a hand
  across the main phases, the upkeep, the end step and the combat steps:
  an `Activate` offer in the active list `MUST` carry `shouldStop=true`,
  except in the active player's beginning of combat step and in the
  priority window after the active player declares attackers.

## Open points

- What decides an absent `shouldStop` in the active player's beginning of
  combat step? There it is present on some offers and absent on others,
  casts and activations alike, and a given ability gets the same answer
  every time in a game. Crew, an ability that makes a land a creature, and
  a flash creature carried it; a pump, a mill and a "can't block" ability
  did not. The rule behind this is unknown. The few offers without it in
  the window after attackers are declared are unexplained too.
- Do sources in exile, the command zone or a library carry the same fields?
  Only hand and graveyard sources have been seen.

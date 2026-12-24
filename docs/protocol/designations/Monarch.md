---
summary: "Monarch designation: the seat that is the monarch, one persistent row that moves between players, and the emblem that carries the monarch's two abilities."
entity: designation/Monarch
---
# Monarch

`Monarch` marks the player who is the monarch. One player holds it at a time,
and it passes to a player whose creature deals combat damage to the monarch.

## Rules grounding

CR 725 gives the monarch two abilities with no source: the monarch draws a card
at the beginning of their end step, and a creature's controller becomes the
monarch when it deals combat damage to the monarch.

## State

| Surface | Role |
|---|---|
| `GainDesignation` | A player became the monarch. The seat is both `affectorId` and `affectedIds`. |
| `Designation` | The persistent state. `affectedIds` names the seat, and there is no `affectorId`. |
| [Emblem](../object_types/Emblem.md) | One object in the Command zone, controlled by the monarch, that lists both abilities in `uniqueAbilities`. |

Both rows carry `DesignationType` `2` with no other detail.

## Lifecycle

1. The ability that makes a player the monarch resolves. Between its
   `ResolutionStart` and `ResolutionComplete`, `GainDesignation` names the
   seat. The same GSM carries the persistent row, and for the first monarch of
   the game the emblem, whose `parentId` is that ability.
2. At the monarch's end step the draw ability is created with the emblem as
   parent and `source_zone` `26`.
3. Combat damage to the monarch creates one ability per creature that dealt it,
   also with the emblem as parent. It is controlled by the player who was the
   monarch.
4. The first of them to resolve publishes `GainDesignation` for the new
   monarch. The persistent row keeps its `id` and names the new seat. The
   emblem keeps its `instanceId` and changes `ownerSeatId` and
   `controllerSeatId`.

No `LoseDesignation` row accompanies the change of monarch.

## Contract

- <a id="Monarch.persistent"></a>**Monarch.persistent.** While a player is the
  monarch, `persistentAnnotations` `MUST` hold one `Designation` row with
  `DesignationType` `2` naming that player's seat in `affectedIds`.
- <a id="Monarch.gain"></a>**Monarch.gain.** The GSM in which a player becomes
  the monarch `MUST` carry a `GainDesignation` with `DesignationType` `2` naming
  the seat.
- <a id="Monarch.moves"></a>**Monarch.moves.** When another player becomes the
  monarch, the row and the emblem `MUST` keep their identities and name the new
  player, and no `LoseDesignation` is sent.

## Open points

- What happens to the row and the emblem when the monarch leaves a game of more
  than two players?

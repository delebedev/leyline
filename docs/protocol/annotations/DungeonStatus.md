---
summary: "DungeonStatus annotation: per-player dungeon progress (current dungeon, room and completed dungeons); detail keys, identities and lifecycle from the first room to completion."
entity: annotation/DungeonStatus
---
# DungeonStatus

## Meaning

Venturing into the dungeon puts a dungeon card into the command zone and
moves its venture marker from room to room (CR 701.49). A dungeon is
completed when it is removed from the game after its venture marker reaches
the bottommost room. `DungeonStatus` publishes one player's
dungeon progress: the dungeon they are in, the room they are in, and the
dungeons they have completed.

## Rules grounding

A player owns at most one dungeon in the command zone at a time (CR 309.3),
and a venture marker on it shows the current room (CR 309.4). When the
marker is on the bottommost room and no room ability of the dungeon is
waiting to resolve, the dungeon is removed from the game (CR 309.6), and the
player completes it (CR 309.7).

## Variants

Persistent only, one row per player who has ventured. The values pick the
state:

| State | `CurrentDungeon`, `CurrentDungeonZCID`, `CurrentRoom` | `AllDungeonsCompleted` |
|---|---|---|
| In a dungeon, none completed | Int32 values | the key with no value |
| Between dungeons | the string `"nil"` on all three | the completed dungeons |

## Fields

| Field | Role |
|---|---|
| `affectorId`, `affectedIds` | The player's seat. |
| `CurrentDungeon` | The card definition (`grpId`) of the current dungeon. |
| `CurrentDungeonZCID` | The instance ID of that dungeon card in the command zone. |
| `CurrentRoom` | The ability definition of the room the venture marker is on. |
| `AllDungeonsCompleted` | The card definitions of the dungeons the player has completed. The key is present with no value while there are none. |

## Identity model

The dungeon is a public `GameObjectType_Card` of type `CardType_Dungeon` in
the Command zone. Its `uniqueAbilities` list one ability per room;
`CurrentRoom` is the `grpId` of one of them. A room's ability on the stack is
an [Ability](../object_types/Ability.md) with the dungeon card as parent.

## Lifecycle

1. The venture ability resolves. In the GSM that completes it, the first
   venture puts the dungeon card into the Command zone, the row appears with
   the room entered, and that room's ability is created from the dungeon card
   with `source_zone` `26`.
2. Each later venture publishes the row again under the same `id` with the new
   `CurrentRoom`, in the GSM that creates that room's ability.
3. The GSM in which the last room's ability resolves deletes the dungeon
   object. The row keeps its `id`, its three current keys become `"nil"`, and
   the dungeon joins `AllDungeonsCompleted`.

The marker's move has no transient row of its own.

## Contract

- <a id="DungeonStatus.persistent"></a>**DungeonStatus.persistent.**
  `DungeonStatus` `MUST` be carried in `persistentAnnotations`, with the
  player's seat as `affectorId` and as the only entry of `affectedIds`.
- <a id="DungeonStatus.current"></a>**DungeonStatus.current.** While the
  player is in a dungeon, `CurrentDungeon`, `CurrentDungeonZCID` and
  `CurrentRoom` `MUST` be Int32 values naming the dungeon's definition, its
  object in the Command zone and one of that object's room abilities.
- <a id="DungeonStatus.same-row"></a>**DungeonStatus.same-row.** A venture
  into a later room `MUST` publish the row again under its existing `id`.
- <a id="DungeonStatus.completed"></a>**DungeonStatus.completed.**
  *(provisional)* When a dungeon is completed, the row `MUST` stay under its
  `id` with the string `"nil"` in the three current keys and the dungeon's
  definition in `AllDungeonsCompleted`. This is grounded for a player's first
  completed dungeon.

## Open points

- After a second dungeon is started, does `AllDungeonsCompleted` keep the
  first beside the new current values? Is a dungeon completed twice listed
  twice?
- When both players have dungeons, does each have a row of their own?

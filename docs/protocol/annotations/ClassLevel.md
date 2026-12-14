---
summary: "ClassLevel: the current level reached by a Class permanent and its battlefield identity."
entity: annotation/ClassLevel
---
# ClassLevel

## Meaning

`ClassLevel` is a persistent annotation that reports a Class permanent's
reached level after its level ability resolves. A Class enters at level 1.
The level determines which Class abilities are active (CR 717).

## Fields

| Field | Role |
|---|---|
| `affectorId`, `affectedIds` | The Class permanent's battlefield instance ID, once on each field. |
| `Level` | The reached level as an int32. |

## Lifecycle

The level 2 activation puts an ability on the stack. The persistent row
appears as the level ability resolves and describes the permanent on the
battlefield. When the Class leaves the battlefield, its old instance loses
the annotation.

## Contract

- <a id="ClassLevel.permanent-level"></a>**ClassLevel.permanent-level.**
  *(provisional)* When a Class advances to level 2, the server `MUST`
  publish a persistent `ClassLevel` row with `Level` equal to 2 and the
  Class's battlefield instance ID in `affectorId` and `affectedIds`.

## Open points

- Does advancing to level 3 replace the annotation or preserve its row ID?
- Can a Class have a level 1 row before its first level ability resolves?

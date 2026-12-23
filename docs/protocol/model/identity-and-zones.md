---
summary: "Shared identity model: numeric identity domains, the fixed zone layout, stack order, visibility, and how instance IDs are replaced and retired."
read_when:
  - "interpreting an instance ID, zone ID or seat ID in any GRE message"
  - "projecting zones, hidden information or the stack"
  - "allocating, remapping or retiring game object instance IDs"
entity: model/IdentityAndZones
---
# Identity and zones

## Meaning

Seats, zones, game objects, synthetic effects and replacement events share
one numeric identity space. A number's domain comes from the field that
carries it and from its value range; the number alone is not a universal
object identifier.


For the extra player identities and private zones in Leyline's four-seat extension, see
[Commander tables of three and four](../implementation.md#commander-tables-of-three-and-four).

## Identity domains

| Range | Domain | Typical fields |
|---|---|---|
| `1`–`2` | Player seat | `ModifiedLife.affectedIds`, `turnInfo.activePlayer`, result messages |
| `12`, `18`–`38` | Zone | `zoneId`, `ZoneTransfer` `zone_src` and `zone_dest` |
| above `38` | Game object instance | Cards, abilities, tokens and most annotation identities |
| `7000` and above | Synthetic effect | Layered-effect identities |
| `9000` and above | Replacement event | Replacement-effect lifecycle identities |
| absent | System or no source | Phase, game-result and system-owned rows |

The high ranges are conventions of their owning fields, not reserved integer
types. Read each value through the field that carries it.

## Zone layout

Shared zones have one ID. Each seat's personal zones occupy a fixed run.

| ID | Zone | Seat | Default visibility |
|---:|---|:---:|---|
| 12 | PhasedOut | shared | Hidden |
| 18 | Revealed | 1 | Public |
| 19 | Revealed | 2 | Public |
| 24 | Suppressed | shared | Public |
| 25 | Pending | shared | Public |
| 26 | Command | shared | Public |
| 27 | Stack | shared | Public |
| 28 | Battlefield | shared | Public |
| 29 | Exile | shared | Public |
| 30 | Limbo | shared | Public |
| 31 | Hand | 1 | Private |
| 32 | Library | 1 | Hidden |
| 33 | Graveyard | 1 | Public |
| 34 | Sideboard | 1 | Private |
| 35 | Hand | 2 | Private |
| 36 | Library | 2 | Hidden |
| 37 | Graveyard | 2 | Public |
| 38 | Sideboard | 2 | Private |

The recipient's own seat, announced at connection (see
[messages](../stream/messages.md#seat-identity)), turns the fixed per-seat
runs into own and opponent zones.

### Stack order

The Stack zone's `objectInstanceIds` lists the top of the stack first. Spell
cards and ability objects share one order; object type does not group them.
An ability therefore precedes the spell below it while that spell waits on
the stack, as when a cascade ability resolves above the spell that triggered
it.

## Visibility

| Value | Name | Meaning |
|---:|---|---|
| 0 | `None` | Fallback; read as public. |
| 1 | `Public` | Identity is visible to both seats. |
| 2 | `Private` | Identity is visible to the seats listed in `viewers`. |
| 3 | `Hidden` | The zone lists members without exposing their identities. |
| 4 | `Deceptive` | Defined; see Open points. |

A zone's visibility supplies the default for its members.
`GameObjectInfo.visibility` can override it for one object, so a face-down
card's hidden identity belongs to the object rather than to the Exile or
Battlefield zone.

A zone the recipient cannot see into still lists every member in
`objectInstanceIds`. That is how the client shows the size of an opponent's
hand or library. A member carries card identity for that viewer only while it
is revealed. A member is revealed to a seat in these cases, and only these:

- the zone's `viewers` list that seat, as for a revealed hand;
- the object's own `viewers` list that seat along with the zone's owner, as
  for a granted look;
- a request sent to that seat offers the object, as a search does. The
  request is the latest one sent to that seat before the GSM, or the next one
  sent to it after the GSM in the same batch, the usual order when a GSM sets
  up a request.

A member sent with `grpId` 0 carries no card identity, and a `RevealedCard`
object is itself a reveal, so neither needs one of these cases. A seat's own
library is also hidden from it, but the cases above, and the check that
enforces them, cover only zones that belong to another seat.

When a player looks at the top card of their own library and then decides
whether to reveal it, the card reaches that player as a `Private` object in
their library with the player in `viewers`, before the decision. The request
then names an object the player already holds.

## Instance identity over time

A game object's instance ID names one lifetime in one zone. Moving the object
normally allocates a new ID:

1. `ObjectIdChanged` maps `orig_id` to `new_id` in the GSM where the move
   happens.
2. The new ID becomes the object's identity in its destination. The old ID
   is listed in the Limbo zone so the client can reconcile references to it.
   When the recipient could see the object before the move, the same GSM also
   carries the old ID's `GameObjectInfo` with `zoneId` Limbo; a hidden object,
   such as a card in an opponent's hand or library, gets none. Parking the old
   ID in Limbo is not a card movement and carries no `ZoneTransfer`.
3. `diffDeletedInstanceIds` removes game objects from the running diff state.
   It is distinct from `diffDeletedPersistentAnnotationIds`, which retires
   persistent annotations; a GSM can carry either or both.

A resolving permanent spell keeps its stack ID when it enters the
battlefield. A resolving spell that goes anywhere else receives a new ID.

## Contract

- <a id="IdentityAndZones.zone-ids"></a>**IdentityAndZones.zone-ids.** Zone
  IDs `MUST` follow the layout table: each shared zone has its listed ID, and
  each seat's Revealed, Hand, Library, Graveyard and Sideboard zones have the
  IDs listed for that seat.
- <a id="IdentityAndZones.stack-top-first"></a>**IdentityAndZones.stack-top-first.**
  The Stack zone's `objectInstanceIds` `MUST` list the top object first, with
  spells and abilities interleaved in stack order.
- <a id="IdentityAndZones.hidden-listing"></a>**IdentityAndZones.hidden-listing.**
  A zone whose members the recipient cannot see `MUST` still list every
  member in `objectInstanceIds`.
- <a id="IdentityAndZones.hidden-identity"></a>**IdentityAndZones.hidden-identity.**
  A GSM `MUST NOT` send the recipient a game object with the card identity of
  a member of another seat's zone it cannot see, unless that member is
  revealed to it.
- <a id="IdentityAndZones.private-viewers"></a>**IdentityAndZones.private-viewers.**
  A game object with `visibility` `Private` `MUST` list the recipient in its
  `viewers`.
- <a id="IdentityAndZones.own-library-look"></a>**IdentityAndZones.own-library-look.**
  *(provisional)* When a player looks at the top card of their own library
  before deciding whether to reveal it, a GSM sent to that player before the
  decision's request `MUST` carry that card in their Library with `visibility`
  `Private`, its card identity, and the player in `viewers`.
- <a id="IdentityAndZones.look-withdrawn"></a>**IdentityAndZones.look-withdrawn.**
  *(provisional)* When a seat that may look at a library card loses that
  permission while the card stays in the library and another seat still may
  look at it (turn control ending over the opponent's Bolas's Citadel), the
  next GSM to the seat that lost it `MUST` carry the card as a `Hidden`
  object, and the seat that still may look keeps the card as `Private`.
- <a id="IdentityAndZones.limbo-retires"></a>**IdentityAndZones.limbo-retires.**
  When `ObjectIdChanged` replaces an object's ID, the old ID `MUST` appear in
  the Limbo zone's `objectInstanceIds`, with no `ZoneTransfer` for the
  parking. If the recipient had a `GameObjectInfo` for the old ID, the same
  GSM `MUST` send it again with `zoneId` Limbo; otherwise it `MUST NOT` send
  one.
- <a id="IdentityAndZones.resolve-keeps-id"></a>**IdentityAndZones.resolve-keeps-id.**
  A spell that resolves onto the battlefield `MUST` keep its stack instance
  ID, with no `ObjectIdChanged`.
- <a id="IdentityAndZones.resolve-renames"></a>**IdentityAndZones.resolve-renames.**
  A spell that resolves to any zone other than the battlefield `MUST` receive
  a new instance ID through an `ObjectIdChanged` in the same GSM as its
  `Resolve` zone transfer.

## Open points

- What does `Deceptive` visibility project, and on which objects?
- Do other looks at a player's own library, such as a look at several cards
  or a look followed by a choice other than a reveal, send the looked-at
  cards as `Private` library objects too?
- Does any GSM carry a `ZoneInfo` for PhasedOut, or is `12` only an object's
  `zoneId`?
- In what order do Graveyard and Exile list their members?
- When one GSM replaces the same object's ID twice, does the second
  `ObjectIdChanged` always map from the first one's `new_id`?

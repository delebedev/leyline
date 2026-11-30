---
summary: "Empower Jace: the Jace planeswalker token, its creation and loyalty-counter order, its identity, and the counters added to an existing token."
entity: mechanic/EmpowerJace
---
# EmpowerJace

Empower Jace N puts N loyalty counters on a Jace token its controller
controls, creating a blue Jace planeswalker token first when there is none.
It is part of the effect of an ordinary spell or
[Ability](../object_types/Ability.md): a cast, an activated ability on the
battlefield, an activated ability from the graveyard, or a triggered ability.
The token is a [Token](../object_types/Token.md) object announced by
`TokenCreated`; its loyalty arrives as ordinary counters.

## Rules grounding

To empower Jace N, create a blue Jace planeswalker token with 0 loyalty,
"−1: Surveil 1" and "−3: Draw a card" if you control no Jace planeswalker
token, then choose a Jace planeswalker token you control and put N loyalty
counters on it (CR 701.71a). The token enters with 0 loyalty and
survives because the counters arrive within the same resolution, before state-based
actions are checked. The token is not legendary, so a player can control more than one,
for example after copying it.

## Surfaces

| Surface | Entity pages |
|---|---|
| Token creation | [Token](../object_types/Token.md), `TokenCreated` |
| Loyalty counters | `CounterAdded`, `Counter` |
| Loyalty activation | `Activate` action, [Ability](../object_types/Ability.md) |
| Activations left this turn | [LoyaltyActivationsRemaining](../annotations/LoyaltyActivationsRemaining.md) |

## Creation lifecycle

With no Jace token on the battlefield:

1. The empowering spell or ability begins to resolve with `ResolutionStart`.
2. In the same GSM, `TokenCreated` names the token in `affectedIds` and the
   resolving spell or ability as `affectorId`. The `Token` object appears on
   the Battlefield with `grpId` and `overlayGrpId` `106555`, `cardTypes`
   Planeswalker, `subtypes` Jace, `color` Blue, `uniqueAbilities` naming the
   loyalty abilities `208424` (−1) and `208425` (−3) followed by `114`,
   `objectSourceGrpId` the source card, and `parentId` the instance ID the
   resolving spell or ability has in `ResolutionStart`. Its `loyalty` field
   is present but empty. The token joins `EnteredZoneThisTurn` and gets its
   `LoyaltyActivationsRemaining` row.
3. The next GSM carries `CounterAdded` on the token with `counter_type` `7`
   (loyalty), the resolving object as `affectorId` and N as
   `transaction_amount`; the token's persistent `Counter` row; and the
   token's `loyalty` set to N.
4. `ResolutionComplete` follows the counters.

## Counter lifecycle

With one Jace token on the battlefield, the resolution carries `CounterAdded`
on that token and no `TokenCreated`. The token keeps its instance ID.

With two or more Jace tokens, the empowering player chooses which one gets the
counters; only that token gets `CounterAdded`.

## Activation lifecycle

The token's loyalty abilities are offered and activated like any planeswalker's
(CR 606.3). Paying `−1` or `−3` removes loyalty counters as a cost. After one
loyalty ability has been activated this turn, neither is offered again until a
later turn. A token whose loyalty reaches 0 leaves the battlefield as a
state-based action, and its activated ability still resolves.

## Sibling shapes

Tokens from an ordinary token effect enter with their final characteristics
and no counter step. A planeswalker card enters with its printed loyalty
already on its object. The Jace token instead enters with empty loyalty in one
GSM and gets its loyalty from `CounterAdded` in the next.

## Contract

- <a id="EmpowerJace.token-identity"></a>**EmpowerJace.token-identity.** The
  token an empower Jace creates `MUST` be a `Token` object with `grpId` and
  `overlayGrpId` `106555`, `cardTypes` Planeswalker, `subtypes` Jace and
  `color` Blue.
- <a id="EmpowerJace.token-abilities"></a>**EmpowerJace.token-abilities.** That
  token's `uniqueAbilities` `MUST` include `208424` and `208425`.
- <a id="EmpowerJace.creation-affector"></a>**EmpowerJace.creation-affector.**
  The `TokenCreated` row for that token `MUST` name the resolving spell or
  ability as `affectorId`.
- <a id="EmpowerJace.parent"></a>**EmpowerJace.parent.** The token's
  `parentId` `MUST` equal the `affectorId` of its `TokenCreated` row: the
  instance ID the resolving spell or ability has in its `ResolutionStart`,
  even after a spell leaves the stack under a new ID.
- <a id="EmpowerJace.empty-loyalty"></a>**EmpowerJace.empty-loyalty.** In the
  GSM that creates the token, its `loyalty` field `MUST` be present without a
  value.
- <a id="EmpowerJace.counters-next-gsm"></a>**EmpowerJace.counters-next-gsm.**
  When empower creates the token, `CounterAdded` for its loyalty `MUST` be
  published in a later GSM than its `TokenCreated` row.
- <a id="EmpowerJace.counter-affector"></a>**EmpowerJace.counter-affector.**
  `CounterAdded` for the empowered loyalty `MUST` name the resolving spell or
  ability as `affectorId`.
- <a id="EmpowerJace.counters-before-complete"></a>**EmpowerJace.counters-before-complete.**
  `CounterAdded` for the empowered loyalty `MUST` precede the resolving
  object's `ResolutionComplete`.
- <a id="EmpowerJace.existing-token"></a>**EmpowerJace.existing-token.** When
  its controller already controls a Jace token, empower `MUST NOT` publish
  `TokenCreated` and `MUST` publish `CounterAdded` on an existing Jace token.

## Open points

- Which prompt asks the player to choose among two or more Jace tokens?
- Is the token's third `uniqueAbilities` row, ability `114`, carried by every
  planeswalker object or only by tokens?
- Does a triggered empower, such as an enters trigger, publish the same two
  GSMs?

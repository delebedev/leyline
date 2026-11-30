---
name: Mechanic
about: A Magic mechanic or card family that Leyline does not play correctly yet
labels: mechanic
---

<!-- Title: the mechanic and the gap, e.g. "Order simultaneous triggers". -->

**Mechanic:** <!-- name · Comprehensive Rules number · two or three example cards -->

**Reach:** <!-- sets · number of cards · played in constructed, or draft only -->

**Heads:** <!-- Arena, Web, or both -->

## What a player can do today

<!-- Separate what already works from what is missing. "Castable, but the
second choice is made for the player" is more useful than "broken". Name the
puzzle or test that showed it. -->

## Player flow

<!-- The decisions the player makes, in order: cast or activate, each prompt,
what resolves. One line per step. -->

1.

## Grounding

<!-- How we know the target behaviour. Delete lines that do not apply. -->

- Rules: <!-- CR number -->
- Forge: <!-- card script or behaviour that already implements the rules -->
- Closest shipped mechanic: <!-- the mechanic whose offer, prompt and payment
  this reuses, and the one difference from it -->
- Client data: <!-- identities the client already ships: ability rows, token,
  counter and subtype numbers -->
- Protocol: <!-- pages and statements under docs/protocol/, as `protocol: <ID>` -->
- Inferred: <!-- shapes taken from the closest shipped mechanic because no
  protocol statement covers them. Playable work proceeds on these and marks
  them provisional. -->
- Open: <!-- what nobody knows yet, and whether play depends on it -->

## Done when

<!-- Observable checks, each provable by a puzzle, test or head run.
Playable items close the issue. Fidelity items never block them: move the ones
still open into a follow-up issue when the playable items are done. -->

Playable:

- [ ] A puzzle reaches the mechanic and the player completes the flow above.

Fidelity:

- [ ] <!-- a protocol statement the emitted messages must meet -->

## Out of scope

<!-- Related cards or variants this does not cover. -->

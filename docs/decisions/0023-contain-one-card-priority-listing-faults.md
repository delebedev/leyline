---
summary: "ADR: A throw while listing one card's spells or activated abilities lists none for it in a match and fails tests."
read_when:
  - "changing the CardLookup listing functions or FaultContainment"
  - "deciding whether a per-object projection fault should end the game"
---
# ADR 0023: Contain One Card's Priority Listing Faults

## Status

Accepted.

## Context

Leyline lists one card's castable spells (`getAllCastableAbilities`) and
non-mana activated abilities (`getNonManaActivatedAbilities`) through Forge
for the priority window, and again for each state frame (activation
occurrences, ability exhaustion, the actions shown outside priority). Forge
can throw while doing so for one unusual card: a clone of a prepared creature
(#1519), a token copy of a face-down double-faced card (#1527). The exception
ended the game, although every other card's actions could still have been
offered. Both lists are rebuilt at every pass and frame, so a card listed
empty once costs the player at most that card's actions while the fault
lasts.

## Decision

The two listing functions run inside `FaultContainment.contain`, so every
caller is covered at once. In a running match (the server without strict
mode, the browser engine) a `RuntimeException` while listing one card returns
no abilities for that card and is logged at ERROR with the card and the stack
trace. The heads
already surface that level: the server writes it to its log, the browser
engine to the console, which the Web end-to-end suite treats as a failure.

A host that needs to count these faults in production sets
`FaultContainment.reporter`. After the ERROR line it receives a
`ContainedFault`: the card's name, which listing failed, and the exception's
class and message, with no player or game data. The browser engine sets it,
because a production page's console reaches no one. The server leaves it
unset, since its log already reaches operations. A reporter that throws is
logged and ignored.

The build sets the JVM property `leyline.faults=throw` on every Gradle test and
`JavaExec` task, and server strict mode (`DevCheck.strict`) has the same
effect: there the exception is rethrown, so a contained fault still fails the
test or harness run that meets it.

One other fault goes through `FaultContainment.report`: a desktop input that
Forge opens and no client can answer (#1690). `UnansweredInput` notices it when
the game thread is about to wait. If the input's Cancel is a refusal, it is
pressed and the game goes on without the payment or choice. Otherwise the game
loop ends with an error that names the input, card and ability, because any
other answer would be a guess at the player's choice. Tests and harness runs
throw in both cases. `DesktopInputTest` keeps Forge callbacks from reaching
such an input in the first place.

Only these listings are contained. The other per-object seams in a
projection are left to fail:

- Mana abilities and land plays are read directly from Forge with no Leyline
  listing logic, and no fault has been seen there; whether an ability can be
  paid for already turns a throw into "unsure" (`ActionAvailability`).
- `ActionMapper.collectActions` maps abilities Forge has already listed into
  action rows; its faults are Leyline mapping bugs that tests reach.
- Annotations and trigger presentation describe what happened. Dropping one
  object's share would leave the client's picture of the game out of step
  with Forge for the rest of the game, which is worse than a visible stop.

## Alternatives

- **Contain per card in `PriorityActionCandidates`.** The first version did;
  the same listing runs again in every state frame, where it still ended the
  game.
- **Catch at the game loop and skip the pass.** Loses every card's actions
  and leaves the player with nothing to do; the next pass throws again.
- **Contain in every per-object seam.** Hides desyncs in annotations and
  mapping, and makes a regression visible only as a log line.
- **A new error event to the heads.** Needs coupled head changes; the ERROR
  log already reaches the server's error path.
- **Let the Web recognise the ERROR line.** That ties a head to the wording of
  a log message. The fault is Leyline's to announce, so the reporter carries it
  as data.

## Consequences

- A Forge fault on one card no longer ends a match; the player loses that
  card's actions until the fault is fixed, and the log names the card. A host
  with a reporter can count the faults per card.
- Tests and harness runs behave as before: the fault throws.
- A process started without Gradle and without strict mode contains. Local
  servers that should fail loudly set `-Dleyline.faults=throw` or strict mode.
- `FaultContainment` is the one place to add another seam; each new use needs
  the same argument that the dropped share is rebuilt at the next pass, or, as
  for an unanswered input, that the player could have refused.

---
summary: "ADR: A throw while listing one card's priority actions drops that card for the pass in a match and fails tests."
read_when:
  - "changing PriorityActionCandidates or FaultContainment"
  - "deciding whether a per-object projection fault should end the game"
---
# ADR 0023: Contain One Card's Priority Listing Faults

## Status

Accepted.

## Context

At every priority window Leyline asks Forge, card by card, which spells,
abilities and land plays the player has (`PriorityActionCandidates`). Forge
can throw for one unusual card: a clone of a prepared creature (#1519), a
token copy of a face-down double-faced card (#1527). The exception escaped the
priority loop and ended the game, although every other card's actions could
still have been offered. The window is rebuilt at the next pass, so a card
left out once costs the player at most that card's actions for that pass.

## Decision

`PriorityActionCandidates` lists each card inside `FaultContainment.contain`.
In a running match (the server without strict mode, the browser engine) a
`RuntimeException` from one card's listing drops that card's candidates for
the pass and is logged at ERROR with the card and the stack trace. The heads
already surface that level: the server writes it to its log, the browser
engine to the console, which the Web end-to-end suite treats as a failure.

The build sets the JVM property `leyline.faults=throw` on every Gradle test and
`JavaExec` task, and server strict mode (`DevCheck.strict`) has the same
effect: there the exception is rethrown, so a contained fault still fails the
test or harness run that meets it.

Only this seam is contained. The other per-object seams in a projection are
left to fail:

- `ActionMapper.collectActions` maps candidates Forge has already listed into
  action rows; its faults are Leyline mapping bugs that tests reach, and both
  observed faults came from Forge's listing.
- Annotations and trigger presentation describe what happened. Dropping one
  object's share would leave the client's picture of the game out of step
  with Forge for the rest of the game, which is worse than a visible stop.

## Alternatives

- **Catch at the game loop and skip the pass.** Loses every card's actions
  and leaves the player with nothing to do; the next pass throws again.
- **Contain in every per-object seam.** Hides desyncs in annotations and
  mapping, and makes a regression visible only as a log line.
- **A new error event to the heads.** Needs coupled head changes; the ERROR
  log already reaches each head's existing error path.

## Consequences

- A Forge fault on one card no longer ends a match; the player loses that
  card's actions until the fault is fixed, and the log names the card.
- Tests and harness runs behave as before: the fault throws.
- A process started without Gradle and without strict mode contains. Local
  servers that should fail loudly set `-Dleyline.faults=throw` or strict mode.
- `FaultContainment` is the one place to add another seam; each new use needs
  the same argument that the dropped share is rebuilt at the next pass.

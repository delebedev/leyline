---
summary: "Match timers on the GRE stream: timer sets per format, when each clock runs, added time, saved timeouts, forced answers and losing on time."
read_when:
  - "publishing timers in a GameStateMessage or a TimerStateMessage"
  - "charging a timeout, answering for a seat that ran out of time, or showing the rope"
entity: stream/Timers
---
# Timers

## Meaning

Each seat owns a set of timers. A turn clock limits how long the seat may
think. A seat that plays promptly saves timeouts, and a saved timeout extends
a clock that ran out. With none left, the server answers for the seat. A seat
that stops answering altogether loses the game on time.

The client draws the rope from the timer itself. The server sends no message
for the warning.

## Surfaces

| Message | Sent to | Role |
|---|---|---|
| `GameStateMessage` | Both seats | `timers` carries the timers that changed. A `Full` state carries every timer of both seats. `players[].timerIds` assigns timers to seats. |
| `TimerStateMessage` | Both seats | Restates every timer of the seat named by `seatId`, when its clock starts between two states. |
| `TimeoutMessage` | Both seats | The seat named by `seatId` spent a saved timeout. |
| `EdictalMessage` | The affected seat | The server answered a request for this seat. |

Match policy travels in `gameInfo`, and each seat's savings in `players[]`:

| Field | Meaning |
|---|---|
| `gameInfo.maxTimeoutCount` | Most timeouts a seat can hold. |
| `gameInfo.maxPipCount` | Pips that make one timeout. |
| `gameInfo.timeoutDurationSec` | Seconds one timeout adds. |
| `players[].timeoutCount` | Timeouts the seat holds. |
| `players[].pipCount` | Pips the seat holds towards the next timeout. |

## Timer fields

```json
{
  "timerId": 9,
  "type": "TimerType_ActivePlayer",
  "durationSec": 68,
  "elapsedSec": 12,
  "elapsedMs": 12345,
  "running": true,
  "behavior": "TimerBehavior_TakeControl",
  "warningThresholdSec": 30
}
```

| Field | Role |
|---|---|
| `timerId` | Identity referenced by a player's `timerIds`. |
| `type` | The timer's role. |
| `durationSec` | Current limit. It grows as time is added. |
| `elapsedSec`, `elapsedMs` | Time used when the message was built. Absent when zero. |
| `running` | True while the timer advances. Absent when it is stopped. |
| `behavior` | What happens when the timer runs out. |
| `warningThresholdSec` | Where the clock counts as low. How to read it depends on the timer, see below. |

The remaining time is `durationSec` minus elapsed. A receiver advances a
running timer from the moment the message arrives.

`warningThresholdSec` is not measured the same way in every timer:

| Timer | Value | Meaning |
|---|---|---|
| `ActivePlayer` | 30 | Seconds **remaining**. Below it, the turn earns no pip. |
| `Inactivity` of 1020 seconds | 990 | Seconds **elapsed**. The last 30 seconds are low. |
| `Prologue`, `Epilogue`, `NonActivePlayer`, `MatchClock`, `Inactivity` of 150 seconds | 30 | Unconfirmed. |

No message marks the threshold. The client warns from the timer it already
has: in the last 30 seconds of the 1020, the player who is asked sees a text and
a rope, and the other player a small hourglass beside that player's avatar.

## Timer sets

The **turn-clock set** serves ladder and play queues, drafts and Brawl:

| Type | `durationSec` | `behavior` | `warningThresholdSec` |
|---|---|---|---|
| `Prologue` | 120 | `TakeControl` | 30 |
| `Epilogue` | 145 | `TakeControl` | 30 |
| `ActivePlayer` | 61 | `TakeControl` | 30 |
| `NonActivePlayer` | 45 | `TakeControl` | 30 |
| `Delay` | 2 | `StartDelayedTimer` | |
| `Inactivity` | 150 | `Timeout` | 30 |

Timer IDs follow this order: seat 1 has `1` to `6`, seat 2 has `7` to `12`.
Its policy is `maxTimeoutCount=4`, `maxPipCount=3` and
`timeoutDurationSec=30`. An event can add a seventh timer per seat, a
`MatchClock` of 1800 with behavior `Timeout` and warning threshold 30.

The **inactivity-only set** serves bot matches, direct challenges and the
tutorial-style Color Challenge. Each seat has one `Inactivity` timer of 1020
with behavior `Timeout` and warning threshold 990. No policy values are sent,
so there are no turn clocks, pips, timeouts or forced answers. A best-of-three
direct challenge uses the same set in every game.

`Epilogue` is listed but does not run. `TimerType` `Decision` is not in any
set above.

## When clocks run

During a game only a seat with an open request has a running clock. Between
games of a best-of-three direct challenge both inactivity timers can run.

1. **Before the first turn.** `Prologue` and `Inactivity` run while a seat
   chooses the starting player, decides on its hand or puts cards back.
   `Prologue` is one budget for all of these.
2. **First request of a stretch.** The state that carries the request starts
   the seat's `Delay`. No turn clock runs yet. For a request without a state,
   such as `AssignDamageReq`, Leyline follows the request with a
   `TimerStateMessage` for both viewers. The delivery order for a standalone
   request is unconfirmed.
3. **The delay runs out.** The server sends `TimerStateMessage`: `Delay`
   stopped at zero, `Inactivity` running, and the turn clock running. The turn
   clock is `ActivePlayer` on the seat's own turn, otherwise
   `NonActivePlayer`.
4. **The seat answers.** If `Delay` was still running, no turn time is used.
   While the seat keeps being asked, its turn clock or `Delay` goes on without
   a new delay.
5. **The seat is no longer asked.** The turn clock and `Inactivity` stop. The
   turn clock keeps its elapsed time for the rest of the turn.
6. **A new turn begins.** Both seats' turn clocks return to their base duration
   with zero elapsed.

Every kind of request uses these clocks: priority, attackers, blockers,
targets, costs, selections, ordering, searches and damage assignment.

`Inactivity` returns to zero at each answer the player gives. An answer the
server gives does not reset it, so it adds up across forced answers.

In the inactivity-only set there is no `Delay`: `Inactivity` runs from the
request itself and returns to zero at the answer. Nothing carries over to the
next request or the next game.

Between the games of a best-of-three direct challenge, both seats' `Inactivity`
timers run before sideboarding and start again from zero with the
`SubmitDeckReq`. That request carries no other limit.

## Added time

Time is added by raising `durationSec`. Elapsed time is not reduced.

`ActivePlayer`:

| Moment | Seconds added |
|---|---|
| The active player's land, cast, activation or attack submission is completed | 7 |
| Declare attackers begins with a creature able to attack | 20, plus 2 for each able attacker, counted up to the number of creatures the opponent controls |
| Declare blockers begins | 15 |
| First-strike or regular combat damage | 7 |

`NonActivePlayer`:

| Moment | Seconds added |
|---|---|
| Beginning of combat | Up to 15, never past the base remaining time |
| Declare blockers begins | 10, plus 3 for each able blocker, counted up to the number of attackers |
| First-strike or regular combat damage | Up to 7, never past the base remaining time |
| The second main phase begins | 15 |
| The seat's own completed action | Up to 7, never past the base remaining time |

An action counts when it is complete, not at each step of choosing its
targets and costs.

## Pips and saved timeouts

A seat earns one pip when its own turn ends if `ActivePlayer` never fell below
the warning threshold during that turn. A turn in which it did fall below
normally earns none, even when time was added afterwards. The pip that reaches `maxPipCount`
becomes a timeout and the pip count returns to zero. A seat that holds
`maxTimeoutCount` timeouts earns no pips. Both counts start the game at zero
and return to zero when it ends.

## Running out

When a turn clock runs out:

1. **A timeout is saved.** The server spends it at once, without asking. The
   clock keeps running with `timeoutDurationSec` added, and `TimeoutMessage`
   carries that timer and, in `timeoutCount`, the timeouts the seat has
   **left**. Zero is left out. No state follows. This repeats each time the
   clock runs out until none is left.
2. **None is saved.** The server answers the open request. It sends the seat an
   `EdictalMessage` whose `edictMessage` is the client message it applied, then
   the states that follow, as if the seat had answered.
3. **None is saved and `Inactivity` has also run out.** The seat loses the
   game.

`Prologue` cannot be extended. When it runs out the server answers.

While a turn clock is used up, each further request to that seat in the same
turn is answered at once, with no delay. Time added later in the turn can be
used again.

### Forced answers

| Request | Answer in `edictMessage` |
|---|---|
| `MulliganReq` | `MulliganResp` with `AcceptHand` |
| `ActionsAvailableReq` | `PerformActionResp` with `Pass` |
| `DeclareAttackersReq` | `SubmitAttackersReq` |
| `DeclareBlockersReq` | `SubmitBlockersReq` |
| A request the seat may cancel, such as targets or costs of a spell being cast | `CancelActionReq` |
| `SelectTargetsReq` that cannot be cancelled | `SelectTargetsResp` with the first listed targets, then `SubmitTargetsReq` |
| `SelectNReq` that cannot be cancelled | `SelectNResp` with the first `minSel` IDs, in request order |
| `GroupReq` | `GroupResp` with the cards in the first group |
| `SearchReq` | `SearchResp` with nothing found |

Cancelling a cast sends the usual `Full` state with `update=Undo` and offers
the actions again. The next forced answer is then the pass. The attack and
block submissions commit whatever is declared at that moment.

`edictMessage` carries the seat, the `gameStateId` and, except for a
cancellation, the `respId` of the request it answers.

## Losing on time

A seat loses on time when:

- its turn clock runs out with no timeout saved and its `Inactivity` used up.
  `Inactivity` running out first does not end the game: it stops at its
  duration and the turn clock runs on;
- in the inactivity-only set, `Inactivity` runs out.

The result has reason `Timeout` for the game and the match. It uses the
ordinary end of game: the final state, the match result state and
`IntermissionReq`. A loss on time has no `LossOfGame` annotation.

A loss on time ends the match, also in the first game of a best-of-three: the
results name `Timeout` for the game and the match, and no `SubmitDeckReq`
follows. A concession ends only the game.

After a loss on time or a game decided by the rules, the first final state
shows every clock stopped. After a concession an `Inactivity` that was running
still runs in the first final state, and the second one stops it. Turn clocks
return to their start values. A stopped `Inactivity` keeps its elapsed time,
which is its full duration after a loss on time in the inactivity-only set.
These final states describe the game that ended. If a direct challenge
continues, the between-games interval has its own inactivity timing.

A disconnected seat is treated like a silent one. Its clocks run and the
server answers for it. On return it receives a `Full` state with the current
elapsed times and counts, and the open request again. The other seat is sent
nothing about the disconnect or the return.

## Contract

- <a id="Timers.seat-runs"></a>**Timers.seat-runs.** A timer ID `MUST` appear
  in the `timerIds` of at most one seat.
- <a id="Timers.open-request"></a>**Timers.open-request.** A seat's clock `MUST`
  run only while that seat has an open request. That includes the choice of the
  starting player. The exception is `Inactivity` between games of a
  best-of-three direct challenge, before `SubmitDeckReq`.
- <a id="Timers.state-message-seat"></a>**Timers.state-message-seat.** Every
  timer in a `TimerStateMessage` `MUST` be listed in the `timerIds` of the
  seat named by its `seatId`.
- <a id="Timers.server-behaviors"></a>**Timers.server-behaviors.** A timer
  the server sends `MUST` carry behavior `TakeControl`, `Timeout` or
  `StartDelayedTimer`.
- <a id="Timers.set-inactivity-only"></a>**Timers.set-inactivity-only.** In a
  bot match or a direct challenge, each seat `MUST` have exactly one timer, an
  `Inactivity` of 1020 seconds with behavior `Timeout`, and `gameInfo` `MUST
  NOT` carry timeout policy values.
- <a id="Timers.set-turn-clock"></a>**Timers.set-turn-clock.** In a
  turn-clock format, each seat `MUST` have the six timers of the turn-clock
  set and `gameInfo` `MUST` carry its three policy values.
- <a id="Timers.delay-first"></a>**Timers.delay-first.** In a turn-clock
  format, the first request to a seat whose turn clock is stopped and not used
  up `MUST` start its `Delay`, not its turn clock.
- <a id="Timers.delay-expiry"></a>**Timers.delay-expiry.** When `Delay` runs
  out, a `TimerStateMessage` with all the seat's timers `MUST` go to both
  seats, with `Delay` stopped and the turn clock and `Inactivity` running.
- <a id="Timers.turn-reset"></a>**Timers.turn-reset.** The state that begins a
  turn `MUST` return each used or extended turn clock of both seats to its base
  duration with zero elapsed.
- <a id="Timers.inactivity-reset"></a>**Timers.inactivity-reset.** An answer
  from the player `MUST` return `Inactivity` to zero elapsed. A forced answer
  `MUST NOT`.
- <a id="Timers.pip-turn-end"></a>**Timers.pip-turn-end.** A seat below
  `maxTimeoutCount` whose `ActivePlayer` clock stayed above the warning
  threshold `MUST` gain one pip when its turn ends.
- <a id="Timers.timeout-spend"></a>**Timers.timeout-spend.** When a turn clock
  runs out and a timeout is saved, a `TimeoutMessage` `MUST` go to both seats
  with the timer still running, `timeoutDurationSec` added to its duration, and
  `timeoutCount` set to the number left.
- <a id="Timers.forced-answer"></a>**Timers.forced-answer.** When a turn clock
  runs out with no timeout saved and `Inactivity` time left, an
  `EdictalMessage` with the applied answer `MUST` go to that seat only, before
  any state that results from it.
- <a id="Timers.used-up-immediate"></a>**Timers.used-up-immediate.** A request
  to a seat whose turn clock is used up `MUST` be answered at once by a forced
  answer.
- <a id="Timers.loss-reason"></a>**Timers.loss-reason.** A loss on time `MUST`
  carry `ResultReason` `Timeout` in the game and match results.

## Open points

- Exactly when do the two inactivity timers restart between games of a
  best-of-three direct challenge?
- Do best-of-three matches in a queue use the turn-clock set, and what happens
  to pips, timeouts and any `MatchClock` between games and during sideboarding?
- What happens when time runs out during sideboarding, in a later game of a
  best-of-three, or while the seat is disconnected from one?
- How do the clocks run while both seats change their decks?
- When does `MatchClock` run, and does running out end the game or the match?
- Does an answer save the seat when `Inactivity` is used up but its turn clock
  is still running?
- Which turns still earn a pip after `ActivePlayer` fell below the warning
  threshold?
- Does the client's warning go away when the player answers in the last 30
  seconds of the 1020?
- Is the threshold of 30 on the other timers remaining or elapsed time?
- What is the forced answer to `OrderReq`, `AssignDamageReq`,
  `OptionalActionMessage`, `DistributionReq` and `NumericInputReq`?
- When a seat has already chosen a target and can still cancel, what decides
  between submitting and cancelling?
- Does any format use `Decision` timers, or run `Epilogue`?

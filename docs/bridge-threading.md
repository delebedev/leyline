---
summary: "Current cross-thread bridge contract: execution domains, publication ownership, projection commit, and safe points."
read_when:
  - "modifying GameBridge, MatchSession, MatchCutCoordinator, BundleBuilder, or engine callbacks"
  - "debugging state-id ordering, snapshot timing, delivery ordering, or stale interactions"
  - "adding a producer that closes, commits, or delivers a gameplay cut"
---
# Bridge Threading

This document owns the cross-class execution and ordering constraints that the
type system does not express. System shape lives in
[`architecture.md`](architecture.md); durable direction and rationale live in
[ADR 0015](decisions/0015-functional-core-imperative-shell.md).

## Execution domains

| Domain | Runs | Coordination |
|---|---|---|
| Engine thread | Forge loop, callbacks, event dispatch, safe-point cut commits | Sole owner of the live Forge graph |
| Interactive entrants | Native and in-process host input and tests | `ConnectionState.sessionLock` serializes `MatchSession` entry |
| Runtime delivery observer | One per live human `MatchConnection` | Waits for coordinator feed notifications, then enters `sessionLock` to drain |
| Spectator pump | Drains its viewer feed and delivers committed output | Coordinator `feedLock` protects publication/drain |
| Sink caller | Observes committed prompt metadata and calls `MessageSink.send` | Runs on the initiating session or pump domain |

Engine confinement makes a live read physically stable only on the engine
thread. It does not make an event callback a safe projection boundary because a
callback can run inside a larger mutation burst.

## Mutable-state ownership

| Mutable place | Owner |
|---|---|
| Live Forge graph | Engine thread |
| Retained executable handles | Owning family runtime under `feedLock`; sessions receive only exact claims or immutable values |
| Client settings and priority presentation policy | `PriorityPolicyRuntime` |
| Interaction correlation, committed viewer feeds, and terminal failure | `MatchCutCoordinator` and its family runtimes under `feedLock` |
| Client-facing identities, cursors, annotations, and logical output | One committed `ProjectionState` behind `GameBridge.projectionLock` |
| Per-connection admission and delivery | `ConnectionState.sessionLock` |
| Current session per attachment | `MatchRegistry.Registration`; private volatile reference, written under the registry match-key operation |

Session handlers parse client messages into immutable values. They do not read
the live Forge graph to reconstruct an action, combat declaration, prompt
answer, or priority decision.

## Lock order

The acquisition order is:

1. `sessionLock`, when a connection is admitting or delivering work;
2. coordinator `feedLock`, for interaction state, cut preparation, installation,
   and committed feeds;
3. `projectionLock`, briefly, for the revision-checked `ProjectionState` swap.

`feedLock` may be acquired without `sessionLock`. No path acquires `feedLock`
while holding `projectionLock`, and no drainer waits for the engine while holding
`feedLock`.

Drainers and event subscribers requesting a future cut use `feedLock`.
Action-window visibility and prompt correlation may be read without `feedLock`
from volatile state written while holding it. Those reads are observation only;
they do not claim or complete a window.

Read-only runtime advice enters through the owning match handle and then the
human session's `sessionLock`. The engine is already blocked on the published
prompt while Forge AI inspects the game. Each session shares one serialized
proposal service with autonomous delivery because both temporarily use the same
Forge controller slot. The caller checks the prompt identity again after the
consult and returns an unavailable proposal if it changed. This path never
holds `feedLock` during the consult and never submits a response.

A player leaving can close another player's open priority window from outside,
which would set the engine going in the middle of a consult.
`GameActionBridge.whileAsked` therefore holds the window for the consult: a
withdrawal meanwhile is refused and stays requested, and the release repeats it,
also when the consult throws. Nobody blocks on the hold. It refuses only a
withdrawal: the window's own time limit, or its player leaving, can still release
the engine during a consult. A priority prompt whose
window is no longer open gets no consult, and the proposal says it is stale.

## Initial handoff readiness

Match startup with mulligans enabled must reach the actual `WaitingKeep` handoff
before returning to initial-hand and mulligan-request publication. Engine-loop
failure or expiry of the readiness deadline aborts startup; neither is a successful
ready state.
`Match` owns cleanup of a failed start even before registry insertion. Its
idempotent close releases the started loop and listeners, preserves the startup
exception, and restores caller interruption after cleanup.

Initial, accepted-redraw and keep-to-tuck readiness share one monotonic deadline
policy in `GameBridge`. Rejected answers return without entering a readiness
wait. Accepted redraws require a newer prompt sequence, including the forced
final tuck; a kept paid mulligan requires `WaitingTuck`. Expiry, interruption,
engine failure or coordinator teardown throws instead of returning a rejected
answer or allowing an unpublished transition to disappear. A readiness failure
terminalizes the existing coordinator before any later cut can publish.

`MulliganHandler` completes the accepted response through coordinator
publication and delivery, or tears down the registered match through
`MatchRegistry` and `Match.close`. Cleanup preserves the original exception and
suppresses a cleanup failure; interruption is restored after resource release.
Engine readiness waits at this pre-game boundary do not hold `sessionLock`.
Publication and delivery of the player's deal, mulligan request, and accepted
redraw or tuck cuts do: the observer drains under that lock, so it cannot take a
mulligan batch before the caller sends it. The observer is armed from startup
or reattachment so an engine auto-keep still reaches the client. A successful
final keep or tuck delegates once to `MatchSession.onMulliganKeep`, the sole
post-keep horizon waiter and drainer.

The response boundary retains its original session identity and bridge before
waiting. Failure teardown conditionally detaches registrations under the existing
match-key creation operation only if that bridge is still current. A concurrent
disconnect, eviction or same-ID replacement cannot redirect the old completion
to a new match or its connections. Resource closure runs outside the key-scoped
registry operation; a superseded completion can close only its original bridge.

## Publication transaction

When the engine blocks for a visible decision, the delivery signal means the
complete interaction batch is already committed and drainable:

```mermaid
sequenceDiagram
    participant E as Engine thread
    participant C as MatchCutCoordinator
    participant P as Projection core
    participant S as DeliverySignal
    participant M as MatchRuntimeDeliveryObserver

    E->>C: publish immutable interaction window
    C->>P: compile tentative transition
    P-->>C: messages + next projection state
    C->>C: install and enqueue under feedLock
    C->>S: signal after commit
    E->>E: block on exact window
    S-->>M: observer wakes
    M->>C: drain committed batch
```

Under `feedLock`, a prepared cut enqueues all viewer batches, installs its
projection transition under `projectionLock`, runs its install callbacks,
acknowledges any playback boundary, and only then signals delivery. Replacement
batches supplied to the installer are retired after enqueue and restored on a
pre-install failure. That failure removes only the new cut's batches. Once
projection installs, allocation and publication are not rewound. Committed
logical identifiers and output ordinals remain monotonic; sessions and
transports may read their horizons but cannot allocate them.

Settings acknowledgements and concession are session-triggered coordinator
publications. Settings acknowledgement uses no Forge state. The concession
outcome is a value derived from stable seats and the client command, while its
publication materializes current Forge state on the session caller. Both use
the ordered cut transaction under `sessionLock` then `feedLock`; neither
advances Forge. These paths and the clock below are shell integration exceptions to the default
engine-thread owner.

A concession between two people stops the engine loop first, so that nothing
changes the game while its last state is read. The stop interrupts whatever the
engine waits for. An open question that fails for that reason ends the engine
thread only; the coordinator stays open and commits the result.

A concession among more than two players, of whom several are people, publishes
nothing on the session thread: the others play on. It only marks the seat's
`SeatDeparture`. That ends the engine's open wait for this player the way its
timeout would, later questions to them take their unprompted default, and the
other people's open priority windows close with a recheck. `concedeLeavers` then
applies the concession on the engine thread between two actions, and Forge's next
state-based check removes the player.

With `engine.timer` on, a clock that runs out is a third publication
outside the engine thread. `MatchClocks` keeps one wake-up, for the earliest
deadline, and it runs on a pool thread without `sessionLock`. It decides under
`feedLock`, the lock an arriving answer takes in `MatchClocks.answering`, so
exactly one of the two counts. With `turn_clocks` the same wake-up commits the
`TimerStateMessage` that starts a turn clock when the delay ends. Where the others play on, it only marks the
seat's `SeatDeparture`; otherwise it commits the terminal cut there. After it
releases `feedLock` it finishes the departure (`leaveTable`) or stops the engine
loop (`stopAfterForfeit`). A failure ends the match through the coordinator.

An uncaught failure on the engine thread ends the match. `GameLoopController`
cancels the open waits and then, as its last act, reports the crash once. That
fails `MatchRuntimeHandle.result`, so a host learns of it without a player
sending anything. A finished game, a concession and `close` are not failures.

Every coordinator-backed interaction preserves these rules:

1. Freeze projection values and exact executable handles on the engine thread.
2. Commit the complete state-and-request batch before signalling.
3. Correlate answers to the exact request message and game-state identifiers.
4. Resolve original handles only within the owning runtime.
5. Retire response, timeout, supersession, and teardown through one winner.
6. Treat materialization, install, or delivery failure as terminal when Forge
   cannot safely continue past the unpublished boundary.

Some interactions accept an ordinary default on choice timeout. That is a
prompt policy, not permission to continue after failed publication.

A synchronous default path publishes no window and therefore emits no signal.
Priority `Skip` likewise closes no journal and allocates no protocol state.

## A response whose Forge code can ask

A session thread never waits for a command's reply while the game thread runs
Forge code that can ask the player something: the question is delivered under the
`sessionLock` that the waiting thread holds. Activating a mana source during a
cost payment is such a command. It is admitted and returns at once; the session
then waits for the next horizon, which is the question or the payment published
again. Until then the command stays in flight, so the payment accepts no other
response.

## Delivery limits

Projection and delivery have separate timelines:

| Timeline | Advances when | Meaning |
|---|---|---|
| Projection state and viewer cursor | A complete transition installs | Baseline for the next compile |
| Committed feed | The fixed batch is enqueued | Batch may be drained |
| Sink handoff | `MessageSink.send` is invoked successfully | Server delivery attempt, not client acknowledgement |

A transport must keep the order of `MessageSink.send` calls whichever thread makes
them. After startup, `sessionLock` sets that order for a player's `MatchSession`.
Familiar startup sends and the spectator pump call the sink without that lock.
On the native head, calls come from the channel's event loop and from
other threads, such as the delivery observer and the spectator pump, so
`NettyMatchOutput` passes every call through one queue that only the event loop
empties.

Never use a viewer cursor as client-awareness state. If behavior depends on
delivery, represent delivery explicitly.

`MatchRuntimeContinuation` waits for one engine horizon, drains committed batches
in order, and acknowledges an exact `SYNC_ONLY` barrier only after successful
delivery. An iterative response that does not release the engine does not wait
for another horizon.

Each engine horizon retains the configured priority-wait timeout. A drain whose
engine publishes nothing more returns without failure when that wait expires,
and the delivery observer handles any later horizon. A drain that keeps
releasing synchronization stops has two stalled limits and one absolute
ceiling, all judged once a stop is published. The stalled limits count only
stalled stops. A stop is stalled unless its stack is smaller than at the
previously released stop. A stop that shrinks the stack, and the time the
engine spent publishing it, are progress and are not charged. A slow resolution
is credited before its time can exhaust a limit. One land drop under a
large landfall board can put over a hundred triggers on the stack. Each
resolution is its own stop and shrinks the stack, so that chain completes
however long each resolution takes.

- **Stop-count limit.** Once the drain has released 200 stalled stops, it fails
  after three minutes of stalled time. A combat plus an opponent's whole turn
  releases about 70, so 200 leaves headroom for long legitimate sequences while
  ending a fast endless stream within three minutes.
- **Ceiling.** At any count, the drain fails after ten minutes of stalled time.
  A finite sequence whose AI decisions are slow on the host stays below the stop
  count and may run past three minutes.
- **Absolute ceiling.** A drain fails after thirty minutes outside its longest
  descent. A descent is an unbroken run of stops that each shrink the stack. A
  chain of several hundred landfall triggers can take longer than thirty
  minutes on a slow host; it completes, and the steps after it still have the
  whole ceiling. Progress credit alone has no bound: a stream that pushes many
  objects per cycle and resolves them one by one earns credit for each. Only
  one descent is exempt here, so such a stream ends.

Stack size cannot fall forever, so a descent has no more stops than the stack
at its first stop, and a stop that takes longer than one priority wait ends the
drain. An endless stream therefore keeps releasing stalled stops and reaches a
stalled limit or the absolute ceiling. That includes a stream that refills its
stack, and one whose stack grows for ever: it holds the session lock for
thirty minutes plus its longest descent.

The limits count engine time, not elapsed time. A frozen page or a sleeping
machine stops the engine while the clock keeps advancing, so the gap between
two clock readings in a drain counts for at most thirty seconds. That is longer
than one priority wait, so a running engine is charged in full. A wait that
expires during the suspension ends the drain without failure, and the delivery
observer handles the next horizon.

Exhaustion fails the existing cut coordinator and wakes its action and prompt
waiters, so an automatic stream cannot retain the session lock indefinitely.
A visible player-choice window ends the drain and keeps its own interaction
lifetime.

These limits are containment for unbounded automatic work, including work
that keeps changing state. They do not identify a rules-engine cause. A
committed game-over cut is delivered even after a limit. If Forge completes
before that cut commits, the drain returns without failure and the existing
completion hook and delivery observer finish terminal publication.

The inbound handler drains the horizon released by its accepted response while
holding `sessionLock`. The connection's delivery observer handles horizons
published after that handler returns by taking the same lock and using the same
drain path. An empty feed does not mean a stop was released: a drain that looked
before the stop was published can still take and send its batch. The observer
therefore also runs the drain while its seat has a published, unreleased
`SYNC_ONLY` stop and no game-over cut has committed. It consumes only the
coordinator delivery notification; it does not submit actions or choose
progression policy.

In-process harness callers may wait for named sink output, but do not wait on an
engine horizon or consume the observer notification. Pass-driven harness helpers
return only after the seat's committed feed is empty under `sessionLock` and the
current horizon is in delivered output, because a response may return before the
observer delivers a later horizon. Player, Familiar, and spectator sessions are
delivery-only at the terminal horizon: they drain and deliver their own
committed viewer feed and do not derive terminal state from Forge. Raw match
completion is connection-local and follows the committed terminal drain.

A match between people binds one independent connection per person to the fixed
viewer roster. Each has a delivery observer. Feed and priority notifications wake
all observers, each of which drains only its own seat. Forge still blocks at
one decision at a time. The seat that owns the current decision gets the
request, while the other seats get their own private views of the same game.
Mulligan publication waits for every person's initial bundle.

### Reconnect publication

A match between people can pause one guest's delivery while retaining its seat.
On the next handshake its view is rebased from the committed cursor. Older
queued frames are discarded for that guest. A pending action or prompt is
rebound to the reissued request. An already completed match receives a
terminal full state and result.

An immediate constructed reconnect may re-enqueue its missing initial viewer
batch under `feedLock` with the original output ordinal and logical identifiers.
It does not duplicate a batch already queued or install another projection
transition.

After any later output commits, reconnect instead installs one new cut for only
the returning viewer. That cut carries a current Full state and at most one
decision, re-sent with fresh monotonic message and game-state identifiers: the
mulligan request; otherwise the innermost pending prompt request, chosen across
the `PromptReconnectOwner` runtimes by `PromptTerminalPriority`; otherwise the
retained exact action horizon. The owning runtime rebinds response correlation
only after the replacement cut installs: the action runtime through
`bindReconnectHorizon`, a prompt runtime through
`PromptReconnectHorizon.bindLocked` under `feedLock`. Other viewer feeds are not
rebuilt or redelivered.

Mulligan remains a pre-game execution-domain exception: it drives an engine
interaction outside `sessionLock`. Redraw identity and lifecycle output commit
together through one coordinator lifecycle cut.

## Teardown

Registry attachment, replacement installation and detachment use the existing
match-key operation. Puzzle reconstruction runs there with the connection's
`sessionLock` already held, so a reconnect cannot construct handlers against the
game being replaced. This operation may wait for engine shutdown and initial
priority readiness. Those engine paths do not enter the registry or call host
output. Registry reads remain lock-free. No key operation acquires `sessionLock`.

Replacement output publication runs **after** leaving the match-key operation.
A synchronous host output callback can therefore wait for another thread's
registry work without retaining the key. Observer rearming then checks the exact
registration and installed session under the key; a detached or reconnected
attachment cannot rearm a newer connection. Teardown can interrupt publication
and does not wait for `sessionLock`.

Post-handshake dispatch takes the surviving `sessionLock` before reading the
registration's current session, so an entrant queued during replacement cannot
retain old game-bound handlers. Mulligan and London-tuck entry retain their
pre-game execution-domain exception. Superseded connections cannot dispatch or
tear down a newer registration.

Connection teardown stops and invalidates its delivery observer before the
connection can be rebound. Puzzle replacement invalidates the old generation,
publishes and delivers the replacement's initial horizon under `sessionLock`,
then arms a new observer generation.

Match teardown removes registered connections and sessions, closes session-owned
workers, detaches connection state, and closes the match. Bridge shutdown
terminalizes coordinator waiters, rejects later cuts, wakes delivery and engine
waiters, stops the game loop, and discards registered viewer feeds including any
committed but undrained batches.

Registry detachment clears connection binding and invalidates its delivery
observer under the match key. Observer stop only invalidates its generation and
signals the delivery notification; it does not join a worker or acquire
`sessionLock`. Session worker closure and bridge shutdown run outside the key.

## Safe points and event subscribers

Forge EventBus subscribers execute synchronously on the engine thread, often in
the middle of the operation that raised the event. Ordinary subscribers append
immutable facts and request a cut. They must not:

- inspect Forge for projection after handing work to another thread;
- close the journal or compile a frame;
- allocate protocol identities;
- install, enqueue, deliver, sleep, or wait on external work.

`PhaseHandler` invokes the ordinary completion hook after a successful
`mainLoopStep` mutation burst. Playback defers that cut while simultaneous
trigger entries are pending, so the next prompt or priority publication includes
the creating mutation and trigger together. Terminal publication takes precedence.
Combat card damage and final chapter resolution retain their open mutation batch
until state-based actions settle before priority. Their ordinary completion hook
defers that cut once. A prompt that already closed the journal leaves no pending
batch to defer. Terminal publication still takes precedence.

Narrow completion hooks own attacker declaration, blocker declaration, and combat
teardown cuts. A combat journal may yield
several ordered frames, but the pending cut compiles them as one private fold
and installs only the final combined transition.

A failed or stale install is not rebuilt from a newer live snapshot. It retains
the immutable cut and terminates the path because rebasing would change the
facts that were originally closed.

## Pre-mutation prompts

Effect-choice cuts freeze the exact executing stack entry in the snapshot before
publishing the request. Projection opens its resolution by stack identity and
retains that open boundary across further choices. Completion retires ability
lineage or records a pending spell resolution, so a later state-based choice
cannot reopen the completed interaction. Spell sources must still occupy
the stack; this does not infer an earlier spell identity after a zone change.

Forge can ask for input before performing a mutation that the client must
already present. Such prompts use explicit projection supplements: materialize the
intended state, commit it with the request, then reconcile it after Forge
resumes. Iterative combat echoes use the retained declaration value to project `Declared`
and its recipient or attacker relationship before Forge accepts combat. Deselecting
an eligible creature clears that provisional relationship. Acceptance later
projects the engine's `Attacking` or `Blocking` state.

The supplement is a value owned by the prompt runtime; it is not a
reason to mutate projection state outside compilation.

## Desktop inputs

Forge's own answer to a callback Leyline does not override can be a desktop
input, which parks the engine thread until someone clicks. No client can.
Override the callback, or for a cost its `CostDecision` visitor, so that input
never opens; `DesktopInputTest` names the callback when one is missing.
At run time `UnansweredInput` refuses the input or ends the game
([ADR 0023](decisions/0023-contain-one-card-priority-listing-faults.md)).

## Receive diagnostics

An in-process handle exposes a read-only diagnostic for its latest receive
entrant. The receive scope records decoding, runtime lock entry, action handling,
seat-horizon waits, coordinator waits, output delivery and companion handling.
Each marker carries the elapsed monotonic time in that scope. Nested scopes
restore their containing phase even on failure; the record becomes idle after
receive returns. These observations never acquire engine locks, emit logs,
release waits or alter admission. An older concurrent entrant cannot overwrite
the latest entrant's record. Embedding hosts decide when to inspect or export it.

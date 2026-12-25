---
summary: "GRE message stream: message families, GameStateMessage fields, update and snapshot axes, decision bundling and correlation, seat identity, action and annotation rails, queued state."
read_when:
  - "publishing a GameStateMessage or bundling a decision after it"
  - "choosing update or snapshot type, or rewinding state"
  - "correlating a client response with its request"
  - "filling the GSM action rail or the annotation rails"
entity: stream/Messages
---
# Messages and game state

## Meaning

The GRE stream is an ordered sequence of game states and decisions. A
`GameStateMessage` (GSM) publishes one state as one seat sees it. Decision
messages ask that seat to answer against a state; side-channel messages
update presentation and timers. Client replies are `ClientToGREMessage`
payloads that correlate with the request they answer.

## Message stream

Each server event carries an ordered `greToClientMessages` array. A GSM may
stand alone or be followed by decision messages in the same array, sometimes
with a `PromptReq` ahead of them.

A message's `msgId` names it on the recipient's stream, and a client response
cites the request it answers by that value; see Decision bundling and
correlation. One counter serves every family, side channels and handshake
replies included, so values generally rise and can skip. Delivery order does
not follow them strictly: a queued state can carry a lower `msgId` than a
timer message delivered before it. A `UIMessage` can omit `msgId`.

| Family | Role |
|---|---|
| `GameStateMessage` | Full or incremental state. |
| `QueuedGameStateMessage` | The other seat's still-cancellable commitment, published before a regular GSM closes it. |
| `UIMessage`, `TimerStateMessage`, `TimeoutMessage` | Presentation and timer side channels. No response is expected. |
| Handshake messages | Connection, settings, starting player, mulligan and intermission flow. |
| Decision messages | Typed requests answered by a matching client response; see [prompts](../prompts/README.md). |
| `EdictalMessage` | A client-shaped message submitted on a seat's behalf, carried in `edictMessage`. |

## Game-state fields

| Field | Role |
|---|---|
| `type` | `Full` snapshot or `Diff` against `prevGameStateId`. |
| `gameStateId` | Identity of the published state. |
| `prevGameStateId` | The state this message builds on. |
| `update` | Publication mode; see below. |
| `pendingMessageCount` | Number of messages that follow this GSM in the same array, counting a `PromptReq` as well as decision messages. |
| `players` | Per-seat state, including `pendingMessageType`, the response family the seat owes. |
| `turnInfo` | Active player, priority player, decision player, phase and step, and the phase and step that come next; see Turn information. |
| `zones`, `gameObjects` | Zone and object state; see [identity and zones](../model/identity-and-zones.md). |
| `diffDeletedInstanceIds` | Game objects removed from the running state. |
| `annotations` | One-shot event rows. |
| `persistentAnnotations` | Durable rows, kept until retired. |
| `diffDeletedPersistentAnnotationIds` | Persistent rows retired by annotation ID. |
| `actions` | Board-wide action affordability; see Action rails. |
| `timers` | Timer pool; see [timers](timers.md). |

State IDs form one chain across regular and queued messages. The chain belongs
to the recipient: a state sent only to somebody else takes an ID too, so IDs can
skip, but `prevGameStateId` never names a state this recipient was not sent.

## Turn information

`nextPhase` and `nextStep` name where the turn goes when nobody acts. A client
labels its main button from them, so they accompany every request made during
the turn.

| Now | Next |
|---|---|
| Untap | Upkeep |
| Upkeep | Draw; the precombat main phase when the first draw is skipped |
| Draw | Precombat main |
| Precombat main | Beginning of combat |
| Beginning of combat | Declare attackers |
| Declare attackers, nobody attacking | End of combat |
| Declare attackers, attackers declared | Declare blockers |
| Declare blockers | First-strike damage if a creature in combat has first or double strike, otherwise combat damage |
| First-strike damage | Combat damage |
| Combat damage | End of combat |
| End of combat | Postcombat main |
| Postcombat main | End |
| End | Cleanup |
| Cleanup | Neither field |

They give the direction, not a promise: a step in which nobody has a decision
passes silently, and an effect can still change the order. A main phase as the
next phase carries no `nextStep`.

## Update and snapshot

`update` and `type` are independent axes.

| `update` | Meaning |
|---|---|
| `SendHiFi` | Intermediate high-fidelity state between decision points. Never carries a pending decision. |
| `SendAndRecord` | A recorded state point. May carry a decision. |
| `Send` | An ordinary state point. May carry a decision. |
| `Undo` | A rollback to an earlier state. |

`SendHiFi` is part of the recipient's own stream. It is not an echo of the
other seat's view.

`Diff` is the normal form. `Full` is used for the opening synchronization and
for undo. An undo sends a complete snapshot rather than a reverse diff:
`gameStateId` keeps advancing while `prevGameStateId` names the restored
state.

## Decision bundling and correlation

1. A GSM establishes `gameStateId` and announces `pendingMessageCount`.
2. Exactly that many messages follow it and end the same array. A `PromptReq`
   placed before the decision message, such as a coin-flip or starting-player
   notice, is one of them; a `PromptReq` can also be the only one.
3. A `Full` GSM sent with `update=SendAndRecord`, at game start or after a
   reconnection, can be followed by a decision message without carrying
   `pendingMessageCount`.
4. `players[].pendingMessageType` names the response family each seat owes.
5. The client's response repeats the request's `gameStateId` and echoes its
   `msgId` as `respId`.

Several decisions pending against one state remain separate messages; their
order in the array is part of the interaction.

## Seat identity

The `ConnectResp` message's `systemSeatIds` contains exactly the recipient's
own seat. On later messages `systemSeatIds` addresses the message and can
name both seats; it is not a new seat assignment.

## Action rails

Actions travel on two rails with different content:

| Rail | Content |
|---|---|
| `GameStateMessage.actions` | `ActionInfo` rows, each with a `seatId`: what either seat could currently do. It is board state, restated whether or not the recipient holds priority. |
| `ActionsAvailableReq.actions` | Bare `Action` rows the recipient may submit now, including `Pass` and, when available, `FloatMana`. |

Priority is expressed by the request, not by withholding the state rail.
Cost changes can therefore appear on the state rail while the recipient does
not hold priority. The request rail is specified by `ActionsAvailableReq`.

## Annotation rails

`annotations` carries one-shot events. `persistentAnnotations` carries
durable state that stays in the game state until its ID is listed in
`diffDeletedPersistentAnnotationIds` or its lifecycle retires it. A type can
appear on either rail; the rail belongs to each emission. Order within the
transient array is specified by [annotation ordering](annotation-ordering.md).

Within one GSM a persistent annotation ID appears once: as a row, which
creates or restates it, or as a retirement. A later GSM may restate the same
ID with new members or details, and a `Full` snapshot restates every live
row.

## Queued state

`QueuedGameStateMessage` carries an ordinary GSM payload. It shows the
recipient the other seat's commitment while it can still be cancelled — for
example while that seat selects targets or pays costs for a spell it is
casting. A run of queued states is followed, in the same array, by a regular
GSM that closes the interval.

Queued states are never sent again on the regular rail. A seat's own
commitments travel on the regular rail.

## Forced actions

`EdictalMessage` wraps a `ClientToGREMessage` that the server applied on a
seat's behalf, so the client can reconcile an action it did not submit. It is
sent only to that seat, when the seat has run out of time.
[Timers](timers.md#running-out) lists the answer for each request.

## Contract

- <a id="Messages.gsid-advances"></a>**Messages.gsid-advances.** Every GSM,
  regular or queued, `MUST` carry a `gameStateId` greater than that of every
  earlier GSM on the stream, and `MUST NOT` carry a `prevGameStateId` equal to
  its own `gameStateId`.
- <a id="Messages.prev-last-received"></a>**Messages.prev-last-received.** A
  regular `Diff` GSM `MUST` name in `prevGameStateId` the last GSM its own
  recipient was sent. The `Full` GSM of an opening or a reconnection carries no
  `prevGameStateId` and starts the chain over.
- <a id="Messages.msgid-unique"></a>**Messages.msgid-unique.** A message
  sent to a seat with a `msgId` `MUST NOT` repeat the `msgId` of any earlier
  message sent to that seat.
- <a id="Messages.pending-count"></a>**Messages.pending-count.** A GSM with
  `pendingMessageCount` N `MUST` be followed in the same
  `greToClientMessages` array by exactly N messages, immediately after it and
  ending the array. Each `PromptReq` among them counts toward N.
- <a id="Messages.hifi-no-pending"></a>**Messages.hifi-no-pending.** A GSM
  with `update=SendHiFi` `MUST NOT` carry `pendingMessageCount`.
- <a id="Messages.undo-full"></a>**Messages.undo-full.** A GSM with
  `update=Undo` `MUST` be `type=Full`, with a `gameStateId` that advances the
  chain and a `prevGameStateId` naming the restored earlier state.
- <a id="Messages.resp-correlates"></a>**Messages.resp-correlates.** A client
  response answers the request whose `msgId` equals its `respId` and whose
  `gameStateId` equals its own. A response for which either differs `MUST NOT`
  be applied to that request.
- <a id="Messages.connect-seat"></a>**Messages.connect-seat.** The
  `ConnectResp` message's `systemSeatIds` `MUST` contain exactly one value,
  the recipient's seat.
- <a id="Messages.persistent-id-once"></a>**Messages.persistent-id-once.**
  A GSM `MUST` name each persistent annotation ID at most once across
  `persistentAnnotations` and `diffDeletedPersistentAnnotationIds` together.
- <a id="Messages.action-rail-envelope"></a>**Messages.action-rail-envelope.**
  Every `GameStateMessage.actions` row `MUST` be an `ActionInfo` with a
  `seatId`, and `MUST NOT` be a `Pass` or `FloatMana` action.
- <a id="Messages.action-rail-opponent"></a>**Messages.action-rail-opponent.**
  *(provisional)* Grounded for mana abilities of permanents: the state rail
  `MUST` list actions the opponent could take with public sources it
  controls, under the opponent's `seatId`.
- <a id="Messages.queued-shape"></a>**Messages.queued-shape.** A
  `QueuedGameStateMessage` payload `MUST` be `type=Diff` with `update=Send`,
  and `MUST NOT` carry `turnInfo`, `pendingMessageCount`, `gameInfo` or
  `teams`.
- <a id="Messages.queued-closure"></a>**Messages.queued-closure.** A run of
  queued states `MUST` chain by `prevGameStateId` and `MUST` be closed in the
  same array by a regular GSM whose `prevGameStateId` is the last queued
  `gameStateId`.
- <a id="Messages.queued-other-seat"></a>**Messages.queued-other-seat.**
  Actor-bearing annotations on a queued state `MUST` belong to the seat other
  than the recipient.

- <a id="Messages.next-step"></a>**Messages.next-step.** Outside cleanup,
  `turnInfo` that names a `phase` `MUST` name the `nextPhase`, and the
  `nextStep` unless the next phase is a main phase. A phase or step an effect
  added directly after the current one `MUST` come first, and the last step of
  an added phase `MUST` lead to what would have followed the phase or step it
  was added after. Otherwise the order is that of the table under Turn
  information.

## Open points

- What distinguishes `Send` from `SendAndRecord` on a state that carries no
  decision?
- Does every reconnection resynchronize with a `Full` GSM sent with
  `update=SendAndRecord`, as the observed ones do?
- Which of the other seat's commitments are queued, and which travel only on
  the regular rail?

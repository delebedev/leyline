---
summary: "Priority on the GRE stream: rules priority versus visible decisions, the settings exchange that controls automatic passing, and which windows the server opens under each setting."
read_when:
  - "publishing or suppressing an ActionsAvailableReq"
  - "handling SetSettingsReq, SetSettingsResp or PerformActionResp.autoPassPriority"
  - "changing which phase stops, yields or full control open a priority window"
entity: stream/Priority
---
# Priority

Priority is permission to act, not a requirement to ask the player. The rules
keep every priority window (CR 117.3, CR 117.4) while automatic passing
removes the ones that need no decision. No player receives priority during
the untap step, and the cleanup step normally has none (CR 117.3a, CR 514.3).

Leyline's own policy for which windows become visible is described in
[Priority flow](../../priority-flow.md). This page states only what the stream
carries.

## Requests and state

`turnInfo.priorityPlayer` names the player who holds rules priority. A
visible decision is an `ActionsAvailableReq` addressed to that player. The
GSM action rail (see [messages](messages.md#action-rails)) is board state and
says nothing about whether a decision is pending. A change of
`priorityPlayer`, or an action row, does not by itself mean the client
stops.

The server publishes a GSM for every priority pass, including passes it makes
on the seat's behalf: a GSM naming the seat as `priorityPlayer` that is not
followed by an `ActionsAvailableReq` is a window the server passed
automatically. An ordinary spell can resolve, and play can pass through the
following phases and into the next turn, without another
`ActionsAvailableReq`.

## Settings

The client controls automatic passing through settings. `SetSettingsReq`
carries a change; `SetSettingsResp` returns the accumulated settings after
the change. `ConnectResp.settings` carries the same accumulated shape when a
seat connects.

| Field | Role |
|---|---|
| `stops` | Persistent phase and step stops. One entry per `StopType` and scope: `SettingScope_Team` applies on the seat's own turn, `SettingScope_Opponents` on an opponent's turn. |
| `transientStops` | Stops for a single occurrence of a step, listed with the same types and scopes. |
| `autoPassOption` | The current priority-control option. |
| `defaultAutoPassOption` | The option the client treats as normal play. |
| `stackAutoPassOption` | A separate yield for the current stack. |
| `smartStopsSetting` | Whether the server adds stops it judges meaningful. |
| `manaSelectionType`, `manaPaymentStrategyType` | Automatic or manual mana payment. Newer clients send `manaPaymentStrategyType`. |
| `autoSelectReplacementSetting`, `autoTapStopsSetting`, `autoOptionalPaymentCancellationSetting`, `graveyardOrder` | Client preferences the server echoes. |
| `PerformActionResp.autoPassPriority` | A per-action priority-control value sent with an action. |

A response lists all eleven stop types (upkeep, draw, precombat main, beginning
of combat, declare attackers, declare blockers, first-strike damage, combat
damage, end of combat, postcombat main, end) for both scopes, in `stops` and
in `transientStops`. A request lists only the entries it changes.

Default persistent stops:

| Step | Own turn (`Team`) | Opponent's turn (`Opponents`) |
|---|---|---|
| Upkeep, draw | Clear | Clear |
| Precombat main, postcombat main | Set | Clear |
| Beginning of combat, declare attackers, declare blockers, first-strike damage | Set | Set |
| Combat damage, end of combat | Clear | Clear |
| End | Clear | Set |

### Exchanges

1. **Match start.** After the opening full GSM the client sends one request
   with `autoPassOption` and `defaultAutoPassOption` both
   `ResolveMyStackEffects` and its mana and replacement preferences, and no
   stops. The response echoes them inside the full settings.
2. **Resting option.** After the mulligan decision, before the first turn's
   priority, the server sends a `SetSettingsResp` the client did not request,
   with `autoPassOption=Clear` and `defaultAutoPassOption` still
   `ResolveMyStackEffects`. `Clear` is the current option for the rest of
   ordinary play. Under it the seat's own stack objects resolve without a
   window, as under `ResolveMyStackEffects`.
3. **Pass turn.** The client sends `autoPassOption=UnlessOpponentAction` with
   `SetSettingsReq.turnNumber` naming the current turn, then a separate
   `Pass` action. Cancelling it sends `autoPassOption=ResolveMyStackEffects`.
   The yield does not outlast its turn: the server returns the option to
   `Clear` with a response the client did not request.
4. **Full control.** The client sends `autoPassOption=FullControl`; newer
   clients send `manaPaymentStrategyType=Manual` with it. Switching it off
   sends `ResolveMyStackEffects` and automatic payment. The client does not
   send `Clear` as an `autoPassOption`.
5. **Resolve the stack.** The client sends `stackAutoPassOption=ResolveAll`
   alone, then a separate `Pass`. When the last object on the stack at that
   point resolves, the server sends a response with `stackAutoPassOption=Clear`.
6. **Transient stop.** The client sends `transientStops` with the one or two
   entries it toggles. After the stopped step occurs, the server reports the
   entry as Clear in a response the client did not request.
7. **Action hold.** `PerformActionResp.autoPassPriority` is `Yes` on ordinary
   casts, plays and activations. `No` asks to keep priority after the action.

## Visible windows

Under the resting option, with the stack empty, the server opens a window at
a step whose persistent stop for that turn's scope is Set when the seat has
an action other than passing and producing mana. A Set stop at which the seat
has nothing to do is passed silently. Apart from smart stops and action holds,
a step whose stop is Clear opens no window. On the opponent's
turn this means that, by default, no window opens in upkeep, draw, either main
phase, combat damage or end of combat, even when the seat holds an instant.
Smart stops can open a window in the opponent's main phase after the opponent
acts without using the stack; which condition triggers them is an open point.

The seat's own beginning of combat is narrower. While that step's stop is Set
and spells are the only thing the seat could play, a pass from the main phase
leads straight to the attackers request, unless a spell or ability was on the
stack during the step. An ability the seat can activate can open the window;
which abilities do, and whether a spell limited to combat does, are open points.

With the stack not empty, the top object's controller decides:

- An object of the seat's own on top resolves without a window under `Clear`
  and `ResolveMyStackEffects`. Full control and `autoPassPriority=No` keep
  the window.
- Without a stack yield, an opponent's object on top opens a window on either
  turn and in any step, whatever the stops say, when the seat has an action
  other than passing and mana.

Under `UnlessOpponentAction` set in the precombat main phase of the seat's own
turn, the server passes every remaining priority window of that turn with the
stack empty and declares no attackers. Required choices, such as a trigger's
options, still interrupt the yield. On an opponent's turn an opponent's spell
still opens a response window.

Under `ResolveAll` the server passes the seat's windows while the objects on
the stack resolve down to empty, on either turn. Whether a new opponent object
ends the yield is an open point.

Under `FullControl` the server opens windows the resting option passes,
including the opponent's main phases and the seat's own stack objects.

## Contract

- <a id="Priority.request-to-holder"></a>**Priority.request-to-holder.** An
  `ActionsAvailableReq` `MUST` be addressed to the seat named by
  `turnInfo.priorityPlayer` in the GSM it follows.
- <a id="Priority.no-untap-request"></a>**Priority.no-untap-request.** An
  `ActionsAvailableReq` `MUST NOT` follow a GSM whose `turnInfo.step` is
  `Untap`.
- <a id="Priority.settings-accumulated"></a>**Priority.settings-accumulated.**
  `SetSettingsResp.settings` `MUST` carry the seat's accumulated settings
  after the change, not only the fields the request changed.
- <a id="Priority.settings-all-stops"></a>**Priority.settings-all-stops.**
  `SetSettingsResp.settings.stops` and `SetSettingsResp.settings.transientStops`
  `MUST` each list the eleven step stop types named under Settings, every
  `StopType` other than `StopType_None`, for both `SettingScope_Team` and
  `SettingScope_Opponents`.
- <a id="Priority.resting-clear"></a>**Priority.resting-clear.** In a game a
  seat joins before the mulligan, the server `MUST` send that seat a
  `SetSettingsResp` with `autoPassOption=Clear` after its mulligan decision
  and before its first `ActionsAvailableReq`.
- <a id="Priority.opponent-turn-cleared-stop"></a>**Priority.opponent-turn-cleared-stop.**
  On an opponent's turn, with the stack empty, no transient stop for the step,
  no pending `autoPassPriority=No` hold and the current option `Clear` or
  `ResolveMyStackEffects`, the server
  `MUST NOT` send the seat an `ActionsAvailableReq` in the upkeep, draw,
  combat damage or end of combat step while the seat's `Opponents` stop for
  that step is Clear.
- <a id="Priority.opponent-stack-response"></a>**Priority.opponent-stack-response.**
  With ordinary automatic passing and an opponent's spell or ability on top
  of the stack, the server `MUST` send an `ActionsAvailableReq` when the
  seat can do something besides passing or producing mana.
- <a id="Priority.opponent-stack-no-action"></a>**Priority.opponent-stack-no-action.**
  *(provisional)* Grounded for ordinary automatic passing with an opponent's
  spell on top of the stack, no transient stop for the step, no pending
  `autoPassPriority=No` hold, and no mana ability activated by the seat since
  it last received priority: when the seat can do nothing besides passing or
  producing mana, the server `MUST NOT` send it an `ActionsAvailableReq`.
- <a id="Priority.own-combat-spells-only"></a>**Priority.own-combat-spells-only.**
  *(provisional)* Grounded for the current option `Clear` with no transient
  stop or hold, while no player has acted and no spell or ability, triggered
  abilities included, has been on the stack during the step: when casting spells
  without a timing restriction is the only thing the seat could do besides pass
  and mana, the server `MUST NOT` send it an `ActionsAvailableReq` at its own
  beginning of combat.
- <a id="Priority.action-hold"></a>**Priority.action-hold.** When a cast
  submitted in a `PerformActionResp` with `autoPassPriority=No` completes,
  after its targets and payment, the server `MUST` send the casting seat an
  `ActionsAvailableReq` while the spell is still on the stack.
- <a id="Priority.yield-turn"></a>**Priority.yield-turn.** *(provisional)*
  Grounded for passing the turn: `autoPassOption=UnlessOpponentAction` applies
  to the turn named by `SetSettingsReq.turnNumber`, and the next
  `SetSettingsResp` after that turn ends `MUST` carry `autoPassOption=Clear`.
- <a id="Priority.yield-own-turn-silent"></a>**Priority.yield-own-turn-silent.**
  *(provisional)* Grounded for a yield set on the seat's own turn: while
  `autoPassOption=UnlessOpponentAction` applies to that turn, the server
  `MUST NOT` send the seat an `ActionsAvailableReq` with the stack empty.
- <a id="Priority.yield-skips-attack"></a>**Priority.yield-skips-attack.**
  *(provisional)* Grounded for a yield set in the precombat main phase of the
  seat's own turn: the server `MUST NOT` send `DeclareAttackersReq` for that
  turn.
- <a id="Priority.stack-yield-clear"></a>**Priority.stack-yield-clear.**
  *(provisional)* Grounded for a stack that resolves to empty with no new
  opponent object added: after a `SetSettingsResp` with
  `stackAutoPassOption=ResolveAll`, the server `MUST` send a `SetSettingsResp`
  with `stackAutoPassOption=Clear` before the seat's next
  `ActionsAvailableReq`.

## Open points

- Is a transient stop reported Clear when its step is reached or when it is
  left, and does it survive a turn in which its step does not occur?
- Does `PerformActionResp.autoPassPriority=No` hold past the first window
  after its action, and does it persist across unrelated responses?
- Does an opponent's spell end an `UnlessOpponentAction` yield, or does the
  server keep the yield after the response window? Is a `ResolveAll` stack
  yield ended by a new opponent object, and does a trigger of the yielding
  player's own end either?
- Does a yield set on the seat's own turn after combat, or set on an
  opponent's turn, change which declarations the server requests? Is the
  blocker declaration requested under every opponent-turn yield?
- Which activated abilities, special actions and spells limited to combat open a
  window at the seat's own beginning of combat, and does one open after a spell
  or ability that is not the seat's own trigger resolves there?
- Which windows does `smartStopsSetting` add in the opponent's main phases and
  in cleared steps of the seat's own turn?
- Under which conditions does the server send an `ActionsAvailableReq` that
  offers only `Pass` and mana actions, outside full control? Such requests
  follow no single preceding action.
- Does full control open a window at which the seat has only `Pass` and mana
  actions?

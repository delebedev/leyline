---
summary: "Automatic priority behavior, player overrides, scoped settings and runtime ownership."
read_when:
  - "changing priority visibility, phase stops, full control or yielding"
  - "debugging empty Pass or Resolve windows"
---
# Priority Flow

The messages and settings fields this design uses are specified in the
[priority protocol page](protocol/stream/priority.md).

Forge owns rules priority, stack resolution, phases and required choices.
`PriorityPolicyRuntime` decides whether a rules-priority boundary needs a
visible player decision. Native and in-process heads submit the same settings
and action responses. State-only synchronization still publishes gameplay
changes before the engine advances.

## Normal play

Outside smart stops and explicit controls, priority is automatic when there is no executable non-mana action. A legal
but unaffordable action remains an inactive affordance. Casts and activations
use the same cost, target and mode checks for priority and active offers.
Alternative-zone casts, zero-mana spells and payable non-mana costs count.
Plain mana production does not force a stop, but manually activating mana
retains a visible window to spend it.

A meaningful response to an opponent-controlled stack object stops on either
turn, regardless of ordinary phase preferences. Normal play passes priority
on one's own stack objects except at smart stops. Full control, a bounded action hold or an explicit
stop allows responding to one's own spell or triggered ability.

On an empty stack, an ordinary action pauses at a step whose persistent
stop is set for the turn being played: `Team` stops on the seat's own turn
(defaults: main phases, beginning of combat, declarations, first-strike
damage) and `Opponents` stops on an opponent's turn (defaults: beginning of
combat, declarations, first-strike damage, end step). Baseline preferences
never force an empty decision. A disabled own upkeep or draw
window can be requested with an explicit stop or full control.

At the player's own beginning of combat, spells alone normally do not pause - passing the
main phase leads straight to attackers. An ability the player can activate, a
card they can foretell or suspend, a spell that may be cast only in certain
steps, a one-time stop or full control does. The rule covers the first priority
of the step only: once anything has happened there, such as a trigger, an
opponent's action or a cancelled cast, the player is asked as usual.

Combat declarations, targets, modes, payment, ordering and other required
choices keep their dedicated interaction owners. Priority automation never
answers them. It does not create priority during untap or suppress cleanup
choices supplied by Forge.

## Smart stops

Each seat defaults to `smartStopsSetting=Enable`. A smart stop turns a
window that would pass automatically into a regular action request. It
never chooses an action or pays a cost. Disable removes only these extra
stops. A turn yield or Resolve All takes precedence until it expires.
Full control, a held action and an explicit stop still work independently.

The coordinator checks the current player's available actions against
Forge's live combat, stack and card state. The following are recognition
rules, not a list of card names.

| Window | Why pause | When to keep passing |
|---|---|---|
| After blocks | A mana ability can sacrifice a blocker you control before damage. | A land just taps for mana, or the blocker cannot pay the sacrifice cost. |
| Pending untap | Use a ready tap ability before its source untaps, even with an unrelated trigger above the untap. | An unchanged pending untap was already offered or the source cannot tap. |
| Sacrifice trigger | Use, sacrifice, bounce or blink a permanent about to sacrifice itself, including evoked creatures and Titans. | The trigger's condition fails or the source has left play. |
| Final chapter | Use the Saga while the chapter is on the stack. | It has no available activation or mana ability. |
| End-step land untap | Float mana before a trigger untaps your lands or asks you to select lands. | No eligible land can tap for mana. |
| Your instant or sorcery | Cast or activate a targeted copy effect, including Lutri's entry trigger. | The spell cannot be copied by that effect or the cost cannot be paid. |
| Opposing main phase | Remove an opposing source before its beginning-of-combat or end-step trigger. | No matching live trigger or usable targeted answer. |
| Your upkeep | Remove an opposing source that deals damage or causes life loss when you draw. | Fixed damage falls short of lethal. |
| Your beginning of combat | Tap, phase out or move a creature required to attack. | No such requirement applies. |
| Your end step | Use an activation on a newly arrived permanent or remove a new opposing permanent. | The stack clears without a new relevant permanent. |

These rules deliberately have limited reach. For example, step checks
recognize direct targeted effects, including fixed toughness reduction
to zero and fixed damage against Forge's lethal threshold. The threshold
accounts for deathtouch. They do not simulate a future resolution, search
for combinations, inspect a future draw or cover every modal or mass spell.
Full control remains available for other plays.

## Player controls

- `autoPassOption=FullControl` exposes every rules-priority boundary. `Clear`
  restores the normal `ResolveMyStackEffects` setting.
- Response `autoPassPriority=No` requests one ensuing priority window after
  the accepted action completes successfully. Failed or cancelled actions
  discard the request. It does not enable persistent full control.
- `transientStops` force an exact step for the requested own/opponent scope.
  A future stop survives until reached, remains active within that occurrence,
  and clears when the engine leaves it. Persistent `stops` remain ordinary
  phase preferences.
- `autoPassOption=UnlessOpponentAction` yields for the requested `turnNumber`.
  The turn boundary, a new opponent stack object or an explicit stop ends it.
  `Clear` cancels it. Required choices remain interactive while yielding.
- `stackAutoPassOption=ResolveAll` yields through the current stack batch.
  Removing an existing stack object does not interrupt it. A new opponent
  stack object, an explicit stop or the stack becoming empty ends it.
  Clearing the stack option cancels it.

These are the supported local control lifetimes. They are not a claim that
every native client mode has identical lifetime semantics.

## Ownership and diagnostics

The engine supplies turn, phase, player identity and the ordered stack's
instance/controller identities. Ability controllers come from the stack
instance, not from the source permanent. Completion callbacks confirm action
holds only after the Forge play path succeeds.

The policy owns accumulated settings. Connect and reconnect return its current
snapshot. Expiration produces a settings update through `MatchCutCoordinator`
before the next priority horizon. Sessions only deliver the committed output;
the engine never writes session state. See [Bridge threading](bridge-threading.md).

`event=match.priority_decision` reports the decision reason, visibility,
player, turn, phase and top stack identity/controller. A `reason` of
`smart_stop` identifies an added interruption. The `smart_stop` field
names the opportunity even when a yield or another control wins. `PriorityPolicyRuntimeTest`
covers the decision table and lifetimes. `PrioritySynchronizationFlowTest`
proves the shared session path. The `priority-flow` and `priority-cycling`
puzzle suites cover exhausted turns and payable opponent response windows.

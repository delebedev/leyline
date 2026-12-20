---
summary: "OptionalActionMessage: yes-or-no prompt for an optional effect; source identity, prompt parameters, presentation hints, OptionalActionResp and lifecycle."
entity: prompt/OptionalActionMessage
---
# OptionalActionMessage

`OptionalActionMessage` asks whether the player wants an optional effect to
happen: a "you may" in a resolving spell or ability (CR 609.3), an optional
payment such as a ward cost, or a choice to put a card somewhere. The answer
is yes or no. The request carries no choice domain; what is being decided is
named by its source and its prompt.

Enum values below are written without their type prefix: `Allow_Yes` is
`OptionResponse_Allow_Yes`, `No` is `AllowCancel_No`.

## Request

| Field | Role |
|---|---|
| `systemSeatIds` | The deciding player. |
| `msgId` | Echoed by the response as `respId`. |
| `gameStateId` | The GSM the decision is made against. |
| `prompt` | The instruction for this optional effect, with `CardId` parameters; see below. |
| `allowCancel` | `No`. Declining is an answer, not a cancellation. |

| `optionalActionMessage` field | Role |
|---|---|
| `sourceId` | The object whose effect is optional: the resolving ability on the stack, or the card itself when the effect belongs to a spell or a permanent. |
| `recipientIds` | Objects the effect would act on, when it has any. |
| `optionalActionTypes` | Presentation hints naming the kind of effect, for example `CardMechanicType_ZoneTransfer`, `CardMechanicType_Explore`, `CardMechanicType_Mutate` or `CardMechanicType_PutTopOrBottom`. |
| `highlight` | Extra emphasis for the source. |

The hints vary independently and none changes the response.

## Prompt

The prompt ID is specific to the optional effect, not one value for every
optional action: it is chosen for the instruction the player reads, so
related cards can share one and one card with two optional effects uses two.

Every prompt parameter is `parameterName=CardId` of `type=Number`. The first
names the source card: the card itself when `sourceId` is a card, or the
card the ability came from (its `parentId`) when `sourceId` is an ability.
Further parameters, when present, name other objects the instruction
mentions, usually members of `recipientIds`. A prompt whose text names a
count, such as `{2, Number}` in "Draw {2, Number} cards?", carries that count
as the `numberValue` of its second `CardId` parameter.

### Prompt choice

Leyline chooses the prompt by the shape of the optional effect or cost, never
by card, and only where the prompt's text is true for every card with that
shape. IDs in the last column are provisional: their use for that effect is
unconfirmed.

| Optional effect | Prompt IDs | Unconfirmed |
|---|---|---|
| Search your library for a basic land card; basic land cards | `1250`; `1235` | |
| Search your library for a creature card | `2545` | `2545` |
| Any other search of your library for one card | `11038` "Search your library for a card?" | `11038` |
| Mill one to four cards; more | `8891`, `6030`, `6031`, `9114`; `14697` with the count | |
| Draw one or two cards; more | `1001`, `2447`; `6356` with the count | `2447` |
| Pay 1 to 3 life; more | `3003`, `2233`, `2248`; `8167` with the count | `8167` |
| Gain 1 to 3 life; more | `1056`, `1191`, `1955`; `13172` with the count | `1056`, `1191`, `1955` |
| Pay {E} or {E}{E} | `1151`, `1150` | |
| Put +1/+1 counters on itself | `1402` for one; `6378` with the count | `6378` |
| Sacrifice itself | `12211` with the card as second parameter | |
| Copy a spell; an ability; either | `1215`; `15175`; `9117` | `1215`, `9117` |
| Exile the top card of your library | `13207` | |
| Reveal the one card looked at | `3893` | |
| Reveal cards from the top of your library | `13399` | |
| Return target creature, artifact or any card from your graveyard to your hand | `1063`, `1860`, `1355` | `1860`, `1355` |
| Tap or untap one target | `13947` "Tap {2, CardId}?" or `11874` "Untap {2, CardId}?" with the target as second parameter; for "tap or untap", the one that changes the target | |

Any other optional effect is sent prompt `1159`, which reads "Pay {X}?". It
is a placeholder, known to be wrong for those effects: whether the client
shows an empty prompt `0` or no prompt better is unconfirmed.

## Candidate identity

`sourceId` and the first `CardId` parameter are different identities when the
optional effect belongs to an ability: the ability object on the stack versus
its source card. They are not interchangeable.

## Response

The client answers with `ClientMessageType_OptionalActionResp`, correlated as
in [the message stream](../stream/messages.md#Messages.resp-correlates).

| Field | Role |
|---|---|
| `optionalResp.response` | `Allow_Yes` to let the effect happen, `OptionResponse_Cancel_No` to decline it. |
| `systemSeatId` | May be present; it carries no additional meaning. |

The response does not repeat the source or the hints.

## Lifecycle

1. A GSM publishes the state in which the optional effect is pending, usually
   with its ability on the stack.
2. `OptionalActionMessage` follows in the same batch, as in
   [the message stream](../stream/messages.md).
3. The client answers yes or no.
4. The next GSM shows the outcome: an accepted effect continues, possibly
   into further prompts such as [PayCostsReq](PayCostsReq.md) or
   [SelectTargetsReq](SelectTargetsReq.md); a declined effect is skipped and
   resolution continues.

## Contract

- <a id="OptionalActionMessage.no-cancel"></a>**OptionalActionMessage.no-cancel.**
  The request `MUST` carry `allowCancel=No` and no `allowUndo`.
- <a id="OptionalActionMessage.card-parameters"></a>**OptionalActionMessage.card-parameters.**
  Every outer prompt parameter `MUST` be `parameterName=CardId` of
  `type=Number`, and there `MUST` be at least one.
- <a id="OptionalActionMessage.source-card"></a>**OptionalActionMessage.source-card.**
  The first `CardId` parameter `MUST` equal `sourceId` when `sourceId` names a
  card, and `MUST` equal the ability's `parentId` when `sourceId` names an
  ability.
- <a id="OptionalActionMessage.ability-source"></a>**OptionalActionMessage.ability-source.**
  When the optional effect belongs to a resolving triggered or activated
  ability, `sourceId` `MUST` be the instance ID of that ability on the stack.
- <a id="OptionalActionMessage.commander-recipient"></a>**OptionalActionMessage.commander-recipient.**
  When prompt `144` asks whether to move a commander that has gone to a
  graveyard or exile into the command zone, the state that carries the request
  `MUST` already list the commander in that graveyard or exile under its new
  instance ID, and `recipientIds` `MUST` be exactly that instance ID.
- <a id="OptionalActionMessage.commander-parameters"></a>**OptionalActionMessage.commander-parameters.**
  For that request the `CardId` parameters `MUST` be `0` followed by the
  recipient's instance ID.
- <a id="OptionalActionMessage.commander-accept"></a>**OptionalActionMessage.commander-accept.**
  When that request is accepted, the next state `MUST` move the commander to
  the command zone with an `ObjectIdChanged` whose `orig_id` is the recipient.
- <a id="OptionalActionMessage.resp-binary"></a>**OptionalActionMessage.resp-binary.**
  The server `MUST` treat `Allow_Yes` as accepting the effect and
  `OptionResponse_Cancel_No` as declining it, and `MUST NOT` treat a decline
  as cancelling the enclosing spell or ability.

## Open points

- Which prompt ID belongs to an optional effect outside the
  [prompt choice](#prompt-choice) table, and is there a generic one for
  effects without their own?
- What does `highlight` emphasise, and when is it sent?
- Is `CardMechanicType_None` in `optionalActionTypes` different from sending
  no hint?
- When the source card is no longer in a tracked zone, which object does the
  first `CardId` parameter name?
- For the commander request (prompt `144`), `sourceId` names no object any
  state lists. What does it identify?
- Is prompt `144` also sent for a commander that would go to a hand or a
  library, and what does it name there?

---
summary: "OptionalActionMessage: yes-or-no prompt for an optional effect; source identity, prompt parameters, presentation hints, OptionalActionResp and lifecycle."
entity: prompt/OptionalActionMessage
---
# OptionalActionMessage

`OptionalActionMessage` asks whether the player wants an optional effect to
happen. It covers a "you may" in a resolving spell or ability (CR 609.3), a choice
to move a card, or a permanent's optional normal untap. The answer is yes or no. An optional mana payment
asked while a spell or ability resolves, such as a ward tax or "you may pay
{1}", is not asked here: it is a
[PayCostsReq](PayCostsReq.md#optional-payment-while-resolving) the player
pays or declines. The request carries no choice domain; what is being decided is
named by its source and its prompt.

Enum values below are written without their type prefix: `Allow_Yes` is
`OptionResponse_Allow_Yes`, `No` is `AllowCancel_No`.

## Request

| Field | Role |
|---|---|
| `systemSeatIds` | The deciding player. |
| `msgId` | Echoed by the response as `respId`. |
| `gameStateId` | The GSM the decision is made against. |
| `prompt` | The instruction for this optional effect, with `CardId` parameters; see below. May be absent. |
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
An optional effect with no instruction of its own carries no prompt at all;
the client then shows the source ability with its full text and the two
answers, with no question above them.

Every prompt parameter is `parameterName=CardId` of `type=Number`. The first
names the source card: the card itself when `sourceId` is a card, or the
card the ability came from (its `parentId`) when `sourceId` is an ability.
Further parameters, when present, name other objects the instruction
mentions. Without mechanic hints, a second parameter that names an object,
such as the creature an "exile it" question is about, is also the request's
one recipient; a count names none. A request with hints sets its recipients
by its mechanic: a mutate request names both creatures, and a request can
name a recipient that no parameter names. *(provisional)* A prompt whose
instruction names a count carries that count as the `numberValue` of its
second `CardId` parameter.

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

### Explore

A revealed nonland prompts the player to put that card into their graveyard
or leave it on top of their library. The choice names the revealed card,
which is still in the library. A revealed land goes to hand without asking.

For a resolving stack ability, such as a Map activation, the first `CardId`
names the ability's parent, not the exploring creature. A resolving spell
names the spell card. A permanent that replaces the explore with its own
scry-and-explore effect can name itself instead of the original ability.

### Optional normal untap

During the untap step, a tapped permanent such as The Blackstaff of Waterdeep
may let its controller leave it tapped. The request uses prompt `137` and the
`UntapPermanent` hint. The permanent is both the source and the sole recipient.
The pending GSM is in Beginning/Untap, with the controller as decision player
and no priority player. Accepting untaps the permanent. Declining leaves it
tapped and the turn proceeds. An effect that limits which permanents untap
can instead require a selection among candidates.

## Contract

- <a id="OptionalActionMessage.no-cancel"></a>**OptionalActionMessage.no-cancel.**
  The request `MUST` carry `allowCancel=No` and no `allowUndo`.
- <a id="OptionalActionMessage.no-prompt"></a>**OptionalActionMessage.no-prompt.**
  The request `MAY` omit `prompt`. A request without one is still answered
  with `OptionalActionResp`; the statements on prompt parameters apply only
  when a prompt is present.
- <a id="OptionalActionMessage.card-parameters"></a>**OptionalActionMessage.card-parameters.**
  Every outer prompt parameter `MUST` be `parameterName=CardId` of
  `type=Number`, and there `MUST` be at least one.
- <a id="OptionalActionMessage.source-card"></a>**OptionalActionMessage.source-card.**
  The first `CardId` parameter `MUST` equal `sourceId` when `sourceId` names a
  card, and `MUST` equal the ability's `parentId` when `sourceId` names an
  ability.
- <a id="OptionalActionMessage.recipient"></a>**OptionalActionMessage.recipient.** *(provisional)*
  On a request without `optionalActionTypes` whose second `CardId` parameter
  names an object, `recipientIds` `MUST` be exactly that object's instance ID.
  Scope: the move, sacrifice, transform, tap and untap, and reveal prompts
  that name one card (such as `2217`, `1759`, `3641`, `7018`, `12211`,
  `12344`, `3893`).
- <a id="OptionalActionMessage.count-no-recipient"></a>**OptionalActionMessage.count-no-recipient.** *(provisional)*
  On a request without `optionalActionTypes` whose second `CardId` parameter
  carries a count, `recipientIds` `MUST` be empty. Scope: the draw, mill and
  life-gain count prompts (`6356`, `14697`, `13172`).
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
- <a id="OptionalActionMessage.commander-after-library-choice"></a>**OptionalActionMessage.commander-after-library-choice.** *(provisional)*
  When a resolving effect lets a commander's owner choose between the top and
  the bottom of their library, the request for that choice `MUST` come before
  any command-zone request.
- <a id="OptionalActionMessage.resp-binary"></a>**OptionalActionMessage.resp-binary.**
  The server `MUST` treat `Allow_Yes` as accepting the effect and
  `OptionResponse_Cancel_No` as declining it, and `MUST NOT` treat a decline
  as cancelling the enclosing spell or ability.
- <a id="OptionalActionMessage.explore-prompt"></a>**OptionalActionMessage.explore-prompt.**
  Explore's nonland choice `MUST` use prompt `115` with `ZoneTransfer` and
  `Explore` hints. The revealed nonland `MUST` be the second `CardId` parameter
  and the sole recipient.
- <a id="OptionalActionMessage.explore-source"></a>**OptionalActionMessage.explore-source.**
  When another creature explores because of a Map activation, `sourceId`
  `MUST` name the Map ability and the first `CardId` `MUST` name the Map, not
  the creature.
- <a id="OptionalActionMessage.untap-for-turn-prompt"></a>**OptionalActionMessage.untap-for-turn-prompt.**
  For a tapped permanent whose controller may leave it tapped during their
  untap step, the request `MUST` use prompt `137` with the permanent as its
  sole `CardId` parameter.
- <a id="OptionalActionMessage.untap-for-turn-payload"></a>**OptionalActionMessage.untap-for-turn-payload.**
  The normal untap request `MUST` name the permanent as its source and sole
  recipient and carry exactly the `UntapPermanent` hint.
- <a id="OptionalActionMessage.untap-for-turn-window"></a>**OptionalActionMessage.untap-for-turn-window.**
  The normal untap request `MUST` follow the GSM it names, which `MUST` mark
  one pending message in Beginning/Untap with the controller as decision
  player and no priority player.

## Open points

- Which prompt ID belongs to which optional effect?
- Does an Explore replacement use its permanent as source when it replaces
  an explore from a different card?
- What does `highlight` emphasise, and when is it sent?
- Is `CardMechanicType_None` in `optionalActionTypes` different from sending
  no hint?
- When the source card is no longer in a tracked zone, which object does the
  first `CardId` parameter name?
- For the commander request (prompt `144`), `sourceId` names no object any
  state lists. What does it identify?
- Is prompt `144` also sent for a commander that would go to a hand or a
  library, and what does it name there?

---
summary: "SelectNReq: bounded selection prompt; families, request, candidate identity, response and lifecycle."
entity: prompt/SelectNReq
---
# SelectNReq

`SelectNReq` asks one seat to choose values from a bounded choice domain. The
same request type serves simultaneous-trigger ordering, turn-based discard, resolution
choices over objects or enum values, and mana color choices. The
`context` and `optionContext` pair identifies the family; `listType`,
`staticList` and `idType` identify what the offered values are.

Enum values below are written without their type prefix: `TriggeredAbility`
is `SelectionContext_TriggeredAbility`, `Static` is `SelectionListType_Static`.

## Families

| Family | `context` | `optionContext` | `listType` | Offered values |
|---|---|---|---|---|
| Trigger ordering | `TriggeredAbility` | `Stacking` | `Dynamic` | Pending ability instance IDs |
| Turn-based discard | `Discard` | `TurnBased` | `Dynamic` | Hand object instance IDs |
| Resolution choice | `Resolution` | `Resolution` | `Dynamic`, `Static` or `StaticSubset` | Objects, enum values, definition IDs, zone IDs or prompt-bound values |
| Mana color choice | `ManaFromAbility` | `Resolution` | `Static` | `StaticList_Colors` values |

## Request

The outer GRE message carries the envelope; `selectNReq` carries the
selection.

| Field | Role |
|---|---|
| `systemSeatIds` | The chooser. |
| `msgId` | Echoed by the response as `respId`. |
| `gameStateId` | The GSM the decision is made against. |
| `prompt` | Instruction for the whole decision, with family- or card-specific parameters. Parameter shapes differ between families. |
| `allowCancel` | Absent, `No` or `Continue`. It describes the interaction affordance. `Continue` on a single pick lets the player pick nothing, see [SelectNReq.resp-decline](#SelectNReq.resp-decline). |

| `selectNReq` field | Role |
|---|---|
| `minSel`, `maxSel` | Inclusive bounds on the number of selected values. Both are plain scalars; an omitted value is zero. |
| `context`, `optionContext` | Together identify the family. |
| `listType` | `Dynamic` (values computed for this decision), `Static` (a fixed list) or `StaticSubset` (allowed members of a fixed enum list). |
| `ids` | The offered values, in the domain named by `staticList` or `idType`. Not always instance IDs. |
| `idType` | How `ids` are read when no `staticList` is set: `InstanceId`, `CardGrpId`, `AbilityGrpId`, `ZoneInstanceId` or `PromptParameterIndex`. |
| `staticList` | The enum list that supplies the domain, for example `StaticList_Colors`. |
| `sourceId` | The object whose effect asks for the choice, on source-backed branches. |
| `prompt` | Labels the choice inside the selection. Separate from the outer prompt. |
| `unfilteredIds` | Every object the player sees for this choice; `ids` is the legal subset. |
| `validationType` | `NonRepeatable`: a value is selected at most once. |
| `minWeight`, `maxWeight` | Bounds on the summed weight of the selection. |

## Candidate identity

| Shape | Request | Response values |
|---|---|---|
| Objects | `idType=InstanceId`, object instance IDs in `ids` | Selected instance IDs |
| Complete enum list | `Static`, `staticList`, no `ids`, no `idType` | Selected enum values |
| Restricted enum list | `StaticSubset`, `staticList`, allowed enum values in `ids`, no `idType` | Selected enum values |
| Definitions | `Dynamic`, `idType=CardGrpId` or `AbilityGrpId` | Selected definition IDs |
| Prompt-bound values | `Dynamic`, `idType=PromptParameterIndex`, `ids` aligned with the inner prompt's parameters | Selected parameter indices |
| Zones | `Dynamic`, `idType=ZoneInstanceId`, zone IDs in `ids` | Selected zone IDs |
| Filtered reveal | Every seen object in `unfilteredIds`, legal subset in `ids` | Selected legal instance IDs |

A filtered reveal lets the client show every looked-at or revealed card while
allowing only the legal ones to be picked. A color choice over card colors
uses `StaticList_CardColors` as a restricted list, which can include
colorless.

## Response

The client answers with `ClientMessageType_SelectNResp`.

| Field | Role |
|---|---|
| `gameStateId` | The request's `gameStateId`. |
| `respId` | The request's `msgId`. |
| `selectNResp.ids` | Selected values, in the request's domain. |
| `selectNResp.useArbitrary` | Asks for automatic ordering on the trigger-ordering family. |
| `systemSeatId` | May be present; it carries no additional meaning. |

An empty `selectNResp: {}` selects nothing. It answers an optional choice the
player declines, and a choice whose `ids` offers no legal candidate.

On the trigger-ordering family the client answers one pick at a time: `ids`
holds the single ability to put onto the stack next. It can instead ask the
server to order the abilities itself: `ids=[0]` with
`useArbitrary=OrderingType_OrderArbitraryOnce`. The `0` is a placeholder, not
one of the offered ability IDs.

## Lifecycle

1. A GSM publishes the decision state with `pendingMessageCount` counting the
   request.
2. `SelectNReq` follows that GSM in the same message batch with the same
   `gameStateId`.
3. The client answers with a correlated `SelectNResp`.
4. The next GSM commits the outcome or advances to a follow-up prompt.

Family-specific steps:

- Trigger ordering: the abilities being ordered appear in the Pending zone in
  the GSM before the request, each announced by `AbilityInstanceCreated`. A
  picked ability moves to the Stack zone under the same instance ID, and a new
  request offers the abilities still to be ordered. Targets are chosen once
  the abilities are on the stack.
- Turn-based discard: the chosen hand objects move to the graveyard in the GSM
  after the response.
- Resolution choices: private or revealed candidates are projected to the
  chooser before the request. A look-and-pick effect can continue into
  `OrderReq` for the cards not chosen.
- Zone choice: an effect that searches "your library and/or graveyard" (or
  hand) asks which of those zones to search before any card is offered. The
  search that follows covers exactly the selected zones; selecting none
  searches nothing. The Arena client shows one button per zone and submits
  one zone per click, even when `maxSel` allows more; with `minSel` `0` it
  also offers Decline, which sends an empty selection.

## Contract

The response rule shared by every request applies here:
[Messages.resp-correlates](../stream/messages.md#Messages.resp-correlates).

- <a id="SelectNReq.follows-state"></a>**SelectNReq.follows-state.** The
  request `MUST` follow, in the same message batch, a GSM with the same
  `gameStateId` whose `pendingMessageCount` counts it.
- <a id="SelectNReq.trigger-order"></a>**SelectNReq.trigger-order.** On the
  trigger-ordering family the request `MUST` use `TriggeredAbility` with
  `Stacking`, a `Dynamic` list with `idType=InstanceId` whose `ids` are the
  instance IDs of the abilities being ordered, `minSel` `1`, `maxSel` the
  number of those abilities, and no `sourceId`, under outer prompt `23`. Those
  abilities `MUST` be in the Pending zone in the preceding GSM.
- <a id="SelectNReq.trigger-order-pick"></a>**SelectNReq.trigger-order-pick.**
  *(provisional)* A response selecting one offered ability `MUST` put that
  ability onto the stack next, beneath every ability still to be ordered.
  While two or more abilities remain, the server `MUST` ask again over those
  abilities; the last one goes onto the stack without a request.
- <a id="SelectNReq.trigger-order-arbitrary"></a>**SelectNReq.trigger-order-arbitrary.**
  On the trigger-ordering family the server `MUST` accept `ids=[0]` with
  `useArbitrary=OrderingType_OrderArbitraryOnce` as a request to order the
  abilities automatically.
- <a id="SelectNReq.cleanup-discard"></a>**SelectNReq.cleanup-discard.** A
  turn-based discard `MUST` use `Discard` with `TurnBased`, a `Dynamic` list,
  `idType=InstanceId` and hand instance IDs in `ids`, with no `sourceId`,
  `minWeight` or `maxWeight`.
- <a id="SelectNReq.discard-unless-type"></a>**SelectNReq.discard-unless-type.**
  *(provisional; for an effect that discards N cards unless the discarder
  discards a card of a named type, while the hand holds such a card)* The
  choice `MUST` be one `SelectNReq` over the discarder's hand instance IDs with
  `minSel` `1` and `maxSel` the smaller of N and the hand size, not a separate
  choice between the two branches.
- <a id="SelectNReq.discard-unless-type-refused"></a>**SelectNReq.discard-unless-type-refused.**
  *(provisional; same scope)* A response with fewer than N cards and no card
  of the named type `MUST NOT` be applied; the server `MUST` ask the same
  choice again.
- <a id="SelectNReq.enum-domain"></a>**SelectNReq.enum-domain.** When
  `staticList` is set, `idType` `MUST` be absent, and every value in `ids` and
  in `selectNResp.ids` `MUST` be an enum value of that list.
- <a id="SelectNReq.enum-complete"></a>**SelectNReq.enum-complete.** With
  `listType=Static` and `staticList` set, `ids` `MUST` be empty; every value
  of the list is offered.
- <a id="SelectNReq.enum-subset"></a>**SelectNReq.enum-subset.** With
  `listType=StaticSubset`, `ids` `MUST` list exactly the allowed enum values.
- <a id="SelectNReq.card-colors"></a>**SelectNReq.card-colors.**
  `StaticList_CardColors` values `MUST` be read as `0` colorless, `1` white,
  `2` blue, `3` black, `4` red and `5` green.
- <a id="SelectNReq.parities"></a>**SelectNReq.parities.** *(provisional)*
  For a single-pick odd-or-even choice at resolution, `StaticList_Parities`
  values `MUST` be read as `0` even and `1` odd.
- <a id="SelectNReq.filtered-reveal"></a>**SelectNReq.filtered-reveal.** When
  `unfilteredIds` is present it `MUST` contain every object shown for the
  choice, and `ids` `MUST` be the subset of it that may legally be selected.
- <a id="SelectNReq.resp-domain"></a>**SelectNReq.resp-domain.** Except for
  the automatic trigger-order answer, every value in `selectNResp.ids` `MUST`
  be an offered value: a member of `ids`, or of the whole `staticList` when
  the list is complete. The server `MUST NOT` apply a response that selects
  anything else, or a number of values outside `minSel`–`maxSel`, except the
  empty answer of `SelectNReq.resp-decline`.
- <a id="SelectNReq.resp-empty-ok"></a>**SelectNReq.resp-empty-ok.** An empty
  `selectNResp` `MUST` be treated as a successful answer selecting nothing,
  not as a cancellation or an error, whenever selecting nothing is within the
  bounds.
- <a id="SelectNReq.resp-decline"></a>**SelectNReq.resp-decline.**
  *(provisional)* A request with `allowCancel` `Continue` and `minSel` `1`
  offers a pick the player may decline, such as [Learn](../mechanics/Learn.md).
  The server `MUST` treat an empty `selectNResp` to it as picking nothing.
- <a id="SelectNReq.search-zones"></a>**SelectNReq.search-zones.**
  *(provisional; for a "may search" effect over the searcher's library and
  other zones)* The choice of zones `MUST` be one `SelectNReq` with
  `Resolution` contexts, `listType=Dynamic`, `idType=ZoneInstanceId` and the
  searcher's candidate zone IDs in `ids`, with outer prompt `111` carrying the
  source card as `CardId`. `minSel` `MUST` be `0` and `maxSel` the number of
  offered zones; an empty response declines the search. The server `MUST NOT`
  ask a separate yes/no question for each zone.
- <a id="SelectNReq.library-pick-to-hand"></a>**SelectNReq.library-pick-to-hand.**
  *(provisional)* When a resolving effect looks at the top cards of the
  chooser's own library and asks them to put exactly one or two into their
  hand (Confounding Riddle, Stock Up), the request `MUST` use the
  `Resolution` contexts and equal selection bounds. The outer prompt
  `MUST` carry `1975` for one card or `2490` for two, with two numeric
  `CardId` parameters naming the source instance and the count in that order.
  The inner prompt `MUST` carry a `PromptId` parameter named `Parameter` with
  value `1` or `2`, respectively.
- <a id="SelectNReq.library-split"></a>**SelectNReq.library-split.**
  *(provisional)* When the player splits cards they revealed from their own
  library, one onto the battlefield and the rest into their hand (Cultivate),
  the choice `MUST` be one `SelectNReq` with `Resolution` contexts,
  `minSel` and `maxSel` `1` and the revealed cards in `ids`. The outer prompt
  `MUST` be `1965` carrying the source card as `CardId`; the inner prompt
  `MUST` carry no parameters, and `unfilteredIds` `MUST` be absent.
- <a id="SelectNReq.weight-sentinels"></a>**SelectNReq.weight-sentinels.**
  *(provisional)* On resolution requests with no weight constraint,
  `minWeight` and `maxWeight` `MUST` be the signed 32-bit minimum and
  maximum.
- <a id="SelectNReq.mana-color"></a>**SelectNReq.mana-color.**
  *(provisional)* A color choice made while a mana ability resolves `MUST`
  use `ManaFromAbility` with `Resolution`, `listType=Static` and
  `StaticList_Colors`.

## Open points

- Does a trigger-order response that selects several abilities at once occur,
  and what order does it give them? What distinguishes
  `OrderArbitraryAlways` from `OrderArbitraryOnce` across later batches?
- How does a request to sacrifice permanents while an ability resolves, such
  as Annihilator's, lay out its outer and inner prompts, and does its
  `sourceId` name the resolving ability or the card it came from?
- Do restricted sacrifice prompts ("sacrifice a creature", edicts that let
  each player choose) share that layout?
- What roles do `weights`, `hotIds`, `zoneIds` and `shouldCancel` play, and on
  which families?
- Which outer prompt, `sourceId` and `idType` does a choice among cards
  outside the game, such as a spellbook draft, carry?
- Which mana-producing contexts besides a resolving mana ability use
  `ManaFromAbility`?
- Which outer prompt does a choice per card category among revealed cards
  ("you may put a creature card and/or a land card from among them") carry,
  and does each category get its own request?
- Which outer prompt does a choice over the chooser's hand and the top of their
  library together ("reveal a card from your hand or the top of your library")
  carry?
- Does a zone choice for a search the player must make (no "may") set
  `minSel` to `1`, and does its `sourceId` name the resolving ability or the
  card?

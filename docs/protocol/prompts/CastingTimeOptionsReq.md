---
summary: "CastingTimeOptionsReq: choices made while a spell or ability is put on the stack; option families, Done row, affected object, responses and lifecycle."
entity: prompt/CastingTimeOptionsReq
---
# CastingTimeOptionsReq

`CastingTimeOptionsReq` asks for the choices a player makes while a spell or
ability is being put on the stack (CR 601.2b–c): which modes, whether to pay
an optional cost such as kicker, the value of X, how to pay a hybrid symbol,
and which branch of an alternative cost. Each choice is one row of
`castingTimeOptionReq`; the row's `castingTimeOptionType` selects its
sub-request and the shape of its answer.

Enum values below are written without their type prefix: `Modal` is
`CastingTimeOptionType_Modal`, `Abort` is `AllowCancel_Abort`.

## Families

| Family | Rows | Sub-request | Outer `promptId` |
|---|---|---|---|
| Modes | One `Modal` row | `modalReq` | `23` |
| Optional cost | One row of `Kicker`, `AdditionalCost`, `Bargain` or `Casualty`, then a `Done` row | `manaCost` on the cost row | `23` |
| Repeated cost | One `Replicate` row, then a `Done` row *(provisional: replicate)* | `numericInputReq` | `23` |
| Value of X | One `ChooseX` row | `numericInputReq` | `51` |
| Hybrid payment | One `ManaType` row per hybrid symbol | `selectManaTypeReq` | `23` |
| Alternative-cost branch | One `ChooseOrCost` row | `selectNReq` over prompt-bound labels | `23` |
| Object choice while casting | One `Selection` row | `selectNReq` over instance IDs | `23` |
| [Specialize](../mechanics/Specialize.md) | One `Specialize` row | `selectNReq` | `23` |

The `Done` row of an optional cost stands for casting without that cost. It
carries the base cost in `manaCost` and no `ctoId` or `affectedId`.

## Request

| Field | Role |
|---|---|
| `systemSeatIds` | The player casting or activating. |
| `msgId` | Echoed by the response as `respId`. |
| `gameStateId` | The GSM the choice is made against. |
| `prompt` | `promptId=23` or `51`, with no parameters. |
| `allowCancel`, `allowUndo` | `Abort` with `allowUndo=true` while a cast or activation can still be abandoned. A triggered ability's mode choice carries neither; see [CastingTimeOptionsReq.trigger-no-cancel](#CastingTimeOptionsReq.trigger-no-cancel). |

| Row field | Role |
|---|---|
| `ctoId` | Identifies the row within the request. Absent on `Done`. |
| `castingTimeOptionType` | The family of the row. |
| `affectedId`, `affectorId` | Both the instance ID of the spell or ability being put on the stack. On a `Specialize` row `affectorId` is the creature instead. Absent on `Done`. |
| `grpId` | The card or ability definition. |
| `playerIdToPrompt` | The choosing seat. |
| `isRequired` | `true` on rows that must be answered: `Modal`, `ChooseX`, `ManaType`, `ChooseOrCost`, `Selection` and `Done`. Absent on optional cost rows. |
| `manaCost` | The cost this row adds or, on `Done`, the cost without it. |
| `modalReq` | `modalOptions` (one `grpId` per mode), `abilityGrpId`, `minSel`, `maxSel`, and `excludedOptions` for modes that cannot be chosen now. Per-mode costs appear in `modeCostSolutions`. `repeatedSelectAllowed` lets the response name a mode more than once (CR 700.2d). A choice whose modes spend a budget, such as a Bloomburrow season's paw points, carries `isWeighted` and a `weight` on each option *(provisional)*. |
| `numericInputReq` | `numericInputType=ChooseX`, `maxValue`, `stepSize` and `sourceId`. A `Replicate` row has `numericInputType=ChooseAnyAmount`, `minValue=1`, and a `maxValue` that is not the number of times the player can pay; its row carries `promptId=177` *(provisional)*. |
| `selectManaTypeReq` | `manaColors`, the ways to pay one symbol (for example `ManaColor_TwoGeneric` or a color), and `sourceId`. A hybrid Phyrexian symbol such as `{G/W/P}` has one row listing both colors in printed order, then `ManaColor_Phyrexian`. |
| `selectNReq` | A [SelectNReq](SelectNReq.md)-shaped selection. `ChooseOrCost` uses `IdType_PromptParameterIndex` with one index per branch. `Selection` uses `SelectionContext_Resolution` with `OptionContext_ActivateCast` over instance IDs. |

## Candidate identity

`affectedId` names the object being put on the stack: the card for a spell,
the `Ability` object for an activated or triggered ability, whose `parentId`
is the source card. It is the top of the stack in the GSM before the request.
Modes are identified by their ability `grpId`, not by position.

## Response

The client answers with `ClientMessageType_CastingTimeOptionsResp`,
correlated as in [the message stream](../stream/messages.md#Messages.resp-correlates).

| Family | `castingTimeOptionsResp` payload |
|---|---|
| Modes | `castingTimeOptionResp` with `Modal` and `chooseModalResp.grpIds`, the chosen modes. An empty `chooseModalResp` chooses none. A mode chosen more than once is named once per choice. |
| Optional cost | `castingTimeOptionResp` with the cost row's type and `ctoId` to pay the cost, or with `castingTimeOptionType=Done` alone to decline it. |
| Repeated cost | `castingTimeOptionResp` with `Replicate`, `ctoId` and `numericInputResp.numericInputValue`, the number of payments. A response without the number is refused, and the request is sent again. |
| Value of X | `castingTimeOptionResp` with `ChooseX`, `ctoId` and `numericInputResp.numericInputValue`. |
| Hybrid payment | `castingTimeOptionResps`: one entry per `ManaType` row, each with its `ctoId` and `selectManaTypeResp.manaColor`. |
| Alternative-cost branch, object choice | `castingTimeOptionResp` with the row's type, `ctoId` and `selectNResp.ids`. |

With `allowCancel=Abort` the client can instead send `CancelActionReq` to
abandon the cast or activation, or `UndoReq`.

## Lifecycle

1. The cast or activation puts the card or ability on the stack, published in
   a GSM.
2. `CastingTimeOptionsReq` follows in the same batch, as in
   [the message stream](../stream/messages.md).
3. The client answers.
4. The cast continues (for a triggered ability, on the same instance; see
   [CastingTimeOptionsReq.trigger-target-source](#CastingTimeOptionsReq.trigger-target-source)): targets ([SelectTargetsReq](SelectTargetsReq.md)),
   costs ([PayCostsReq](PayCostsReq.md)), or another
   `CastingTimeOptionsReq` for the next choice. A paid optional cost or a chosen
   X appears as a persistent `CastingTimeOption` annotation on
   the stack object; a declined optional cost leaves none. A paid replicate cost
   leaves no such row on the spell. The replicate trigger carries a persistent
   [AbilityWordActive](../annotations/AbilityWordActive.md) row with
   `AbilityWordName` `Replicate` and the number of payments in `value`.

## Contract

- <a id="CastingTimeOptionsReq.affected-object"></a>**CastingTimeOptionsReq.affected-object.**
  On every row except `Done` and `Specialize`, `affectedId` and `affectorId`
  `MUST` both be the instance ID of the spell or ability being put on the
  stack, an object published on the stack before the request.
- <a id="CastingTimeOptionsReq.resolving-object"></a>**CastingTimeOptionsReq.resolving-object.**
  *(provisional: a triggered ability's choice made while it resolves)* A
  choice a triggered ability makes while it resolves, such as Tireless
  Provisioner's Food or Treasure, `MUST` name that ability's existing stack
  object, and the stack `MUST NOT` gain a second object for it.
- <a id="CastingTimeOptionsReq.prompt"></a>**CastingTimeOptionsReq.prompt.**
  The outer prompt `MUST` be `promptId=51` when the request carries a
  `ChooseX` row and `promptId=23` otherwise, with no parameters.
- <a id="CastingTimeOptionsReq.optional-done"></a>**CastingTimeOptionsReq.optional-done.**
  A request whose only choice is an optional cost (`Kicker`,
  `AdditionalCost`, `Bargain` or `Casualty`) `MUST` end with one `Done` row that carries `isRequired=true`
  and no `ctoId` or `affectedId`, and the cost row `MUST NOT` carry
  `isRequired`.
- <a id="CastingTimeOptionsReq.cost-type"></a>**CastingTimeOptionsReq.cost-type.**
  An optional cost row `MUST` use the type of its mechanic: `Kicker` for
  kicker, `Bargain` for bargain, `Casualty` for casualty, and
  `AdditionalCost` for other optional additional costs that are paid at most
  once.
- <a id="CastingTimeOptionsReq.repeated-cost"></a>**CastingTimeOptionsReq.repeated-cost.** *(provisional: replicate)*
  An optional additional cost that can be paid any number of times `MUST` be
  one `Replicate` row whose `numericInputReq` asks for that number.
- <a id="CastingTimeOptionsReq.modal-single"></a>**CastingTimeOptionsReq.modal-single.**
  A mode choice `MUST` be a request with exactly one row, of type `Modal`,
  with `isRequired=true` and one `modalOptions` entry per mode that can be
  chosen now. A mode that cannot be chosen now `MUST NOT` be in
  `modalOptions`; when listed, it is in `excludedOptions`.
- <a id="CastingTimeOptionsReq.mana-type-rows"></a>**CastingTimeOptionsReq.mana-type-rows.**
  A hybrid payment `MUST` carry one `ManaType` row per hybrid symbol, each with
  its own `ctoId` and a `selectManaTypeReq` listing the payment choices for
  that symbol.
- <a id="CastingTimeOptionsReq.trigger-no-cancel"></a>**CastingTimeOptionsReq.trigger-no-cancel.** *(provisional: a triggered ability's own mode choice)*
  A triggered ability's own mode choice `MUST NOT` carry `allowCancel` or
  `allowUndo`. A trigger that may choose no mode says so with `minSel=0`.
- <a id="CastingTimeOptionsReq.trigger-target-source"></a>**CastingTimeOptionsReq.trigger-target-source.** *(provisional: a triggered ability whose chosen mode targets)*
  The target request's `sourceId`, and the `affectedIds` of
  `PlayerSelectingTargets` and `PlayerSubmittedTargets`, `MUST` name the
  instance the mode request's `affectedId` names.
- <a id="CastingTimeOptionsReq.trigger-stays-listed"></a>**CastingTimeOptionsReq.trigger-stays-listed.** *(provisional: a triggered ability whose mode is chosen)*
  A GSM before the ability's resolution `MUST NOT` delete the instance the
  mode request's `affectedId` names or list the stack without it.
- <a id="CastingTimeOptionsReq.trigger-keeps-grpid"></a>**CastingTimeOptionsReq.trigger-keeps-grpid.** *(provisional: a triggered ability whose chosen mode targets)*
  The ability's game object `MUST` keep the triggered ability's `grpId`
  through targeting and submission.
- <a id="CastingTimeOptionsReq.trigger-target-mode-grpid"></a>**CastingTimeOptionsReq.trigger-target-mode-grpid.** *(provisional: a triggered ability whose chosen mode targets)*
  The target request's `abilityGrpId` and each target's
  `targetingAbilityGrpId` `MUST` be the chosen mode's `grpId`.
- <a id="CastingTimeOptionsReq.resp-modes"></a>**CastingTimeOptionsReq.resp-modes.**
  The server `MUST NOT` apply a `chooseModalResp` naming a `grpId` outside
  `modalOptions` or a number of modes outside `minSel`–`maxSel`.
- <a id="CastingTimeOptionsReq.resp-done"></a>**CastingTimeOptionsReq.resp-done.**
  The server `MUST` accept a `castingTimeOptionResp` of type `Done` as
  declining the optional cost when the request offers a `Done` row, and
  `MUST NOT` apply one when it does not.
- <a id="CastingTimeOptionsReq.resp-mana-types"></a>**CastingTimeOptionsReq.resp-mana-types.**
  The server `MUST` accept a hybrid payment answer that carries one
  `castingTimeOptionResps` entry per `ManaType` row, matched by `ctoId`, each
  naming one of that row's `manaColors`.
- <a id="CastingTimeOptionsReq.resp-cost-type"></a>**CastingTimeOptionsReq.resp-cost-type.**
  A response that pays an optional cost `MUST` carry the cost row's
  `ctoId` and repeat that row's `castingTimeOptionType`.
- <a id="CastingTimeOptionsReq.resp-branch"></a>**CastingTimeOptionsReq.resp-branch.**
  A response to an alternative-cost branch `MUST` carry `ChooseOrCost`, the
  row's `ctoId` and `selectNResp.ids` naming one of the row's
  `selectNReq.ids`.
- <a id="CastingTimeOptionsReq.resp-cost-ctoid"></a>**CastingTimeOptionsReq.resp-cost-ctoid.**
  On every family except modes, the server `MUST` identify the answered row
  by the response's `ctoId`. A `Done` response carries no `ctoId` and is
  exempt; it is governed by
  [CastingTimeOptionsReq.resp-done](#CastingTimeOptionsReq.resp-done).

## Open points

- How is a choice whose modes spend a budget, such as a season's paw points,
  presented? The schema has `isWeighted` and a per-option `weight`; no such
  request has been seen. In particular, does `maxSel` on a weighted request
  bound the chosen modes' summed weights (the budget) or their number? That is
  the part of Leyline's inferred shape most likely to be wrong; see
  [the implementation map](../implementation.md#castingtimeoptionsreq).

- Which object, if any, does the `ctoId` in a mode choice's response name? It
  need not equal the `Modal` row's `ctoId`.
- What does the server do with a `CancelActionReq` sent against a triggered
  ability's mode choice, which offers no cancel?
- What does the server do with a `CancelActionReq` sent against the optional
  costs of a spell cast while another spell or ability resolves, such as a
  cascaded spell: does it withdraw the cast, or answer as `Done`?
- How are several optional costs on one spell, such as kicker with a second
  kicker cost, offered: in one request or one request each?
- Which casts use the `Selection` family, and what do prompts `183` and
  `13201` ask?
- What does the server do with a hybrid payment answer whose combination of
  choices the board cannot pay, though each choice is listed?
- Does a mana ability whose cost has a symbol payable with life send a
  `ManaType` request, and which object does `affectedId` name when the ability
  never uses the stack?
- Does a `ChooseOrCost` row list a branch whose cost the player cannot pay?

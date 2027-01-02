---
summary: "ChoiceResult annotation: transient record of a value a player chose for an effect; object, static-list and declined branches, Choice_Domain, sentiment and ordering."
entity: annotation/ChoiceResult
---
# ChoiceResult

## Meaning

Many effects ask a player to choose something as they resolve or as a
permanent enters: an object to sacrifice, a color, a card type, a creature
type, a card name. `ChoiceResult` publishes the committed choice in the GSM
where it takes effect, so the client can show what was chosen. The prompt
response carries the same value earlier; the annotation is the public record
of it.

## Variants

Transient only, never combined with another type.

| Branch | Discriminator | `Choice_Value` |
|---|---|---|
| Object choice | No `Choice_Domain` | The chosen object's instance ID. |
| Static-list choice | `Choice_Domain` a `StaticList` value | A value of the list named by `Choice_Domain`, such as a `CardColor` or a subtype. |
| Number choice | `Choice_Domain` the string `number` | The number the player chose, such as the number for Expel the Interlopers. |
| Random number | No `Choice_Domain`, `Choice_Options` present | A number chosen at random, such as Tibalt's Trickery's. |
| No choice | `Choice_Value` `-1` | Nothing was chosen, for example a declined optional choice. |

One choice of several values produces one row per value. A choice another
player made, such as the opponent's card type, creature type or color,
reaches the player as the same row, naming the chooser's seat, though the
player was never prompted.

## Fields

| Field | Role |
|---|---|
| `affectorId` | The card or permanent whose effect asked for the choice. A triggered ability's source card is named, not the ability instance. |
| `affectedIds` | The seat of the player who chose, as a one-element list. |
| `Choice_Value` | The chosen value, in the domain of its branch. |
| `Choice_Domain` | The string `number` for a chosen number; otherwise a `StaticList` value naming the list the value comes from: `1` CardColors, `4` CardTypes, `5` SubTypes, `6` Colors, `9` BasicLandTypes, `13` CardNames, `14` Parities. |
| `Choice_Sentiment` | A small integer classifying the choice. Static-list and number rows carry `2`; object rows carry `1` or `2`; a random number carries `5`. |
| `Choice_Options` | On a number chosen at random only: `1`. |

## Identity model

`affectedIds` holds a seat ID, never an instance ID. `Choice_Value` is an
instance ID on the object branch and a list value on the static-list branch;
the two are told apart only by `Choice_Domain`. A random number carries no
`Choice_Domain` either; `Choice_Options` tells it apart from an object. A static-list value is not an
instance ID even when it is a large number, such as a card title for
`CardNames`. `Choice_Domain` uses the same `StaticList` values as
[SelectNReq](../prompts/SelectNReq.md)'s `staticList`.

## Lifecycle

1. A prompt such as [SelectNReq](../prompts/SelectNReq.md) or `PromptReq`
   offers the candidates.
2. The player answers.
3. The next GSM carries `ChoiceResult`, normally as its first annotation and
   before the zone transfers, counters, layered effects and
   [ResolutionComplete](ResolutionComplete.md) that apply the choice.
4. The row lasts for that GSM only.

A number row, chosen or random, is sent but not seen drawn: the Arena client
shows the number in no label, banner or log entry (checked for a number the
opponent chose, one the player chose and a random one). Whether the card
detail on hover shows it is unchecked.

For example, an exploit creature's controller sacrificing a creature produces
a row with the exploit creature as `affectorId`, the controller's seat in
`affectedIds` and the sacrificed creature's instance ID as `Choice_Value`.

## Sibling shapes

[ObjectsSelected](ObjectsSelected.md) is a persistent marker that a selection was committed; it
does not carry the value. A prompt response carries the submitted values
before the result GSM but is not part of the state stream.

## Contract

- <a id="ChoiceResult.transient"></a>**ChoiceResult.transient.**
  `ChoiceResult` `MUST` be carried in `annotations`, never in
  `persistentAnnotations`.
- <a id="ChoiceResult.chooser-seat"></a>**ChoiceResult.chooser-seat.**
  `affectedIds` `MUST` contain exactly one entry, the seat ID of the player
  who chose.
- <a id="ChoiceResult.domain-static-list"></a>**ChoiceResult.domain-static-list.**
  When the choice answered a `SelectNReq` with a `staticList`, the row `MUST`
  carry `Choice_Domain` equal to that list's value.
- <a id="ChoiceResult.card-type-domain"></a>**ChoiceResult.card-type-domain.**
  *(provisional)* For an entry choice from a `CardTypes` list, the row `MUST`
  carry `Choice_Domain` `4` and the chosen `CardType` as `Choice_Value`.
- <a id="ChoiceResult.domain-sentiment"></a>**ChoiceResult.domain-sentiment.**
  *(provisional)* A row with `Choice_Domain` `MUST` carry `Choice_Sentiment`
  `2`.
- <a id="ChoiceResult.number-domain"></a>**ChoiceResult.number-domain.**
  A number a player chooses for an effect `MUST` produce one row with
  `Choice_Domain` the string `number`, `Choice_Value` the number and
  `Choice_Sentiment` `2`, whichever player chose it.
- <a id="ChoiceResult.random-number"></a>**ChoiceResult.random-number.**
  *(provisional)* A number chosen at random `MUST` produce one row with no
  `Choice_Domain`, `Choice_Value` the number, `Choice_Options` `1` and
  `Choice_Sentiment` `5`, naming the player the effect chose for.
- <a id="ChoiceResult.before-resolution"></a>**ChoiceResult.before-resolution.**
  *(provisional)* When the GSM also carries `ResolutionComplete`,
  `ChoiceResult` `MUST` precede it.

## Open points

- What row does a card-type choice constrained to the types shared by other cards produce?

- What does `Choice_Sentiment` classify?
- What does `Choice_Options` count, and does a random number of another
  range carry a value other than `1`?
- Which declined choices produce a `-1` row, and which produce no row?
- Why do a few rows follow other effect annotations in their GSM?

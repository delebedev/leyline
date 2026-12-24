---
summary: "Specialize: the activated ability that turns a creature into one of its five colored versions; the Specialize casting-time option, its color choice and what is still open."
entity: mechanic/Specialize
---
# Specialize

Specialize is an activated ability. Its controller pays its cost, chooses a
color and discards a card of that color or a basic land of the matching type;
the creature then becomes its version for that color for the rest of the game.
The protocol carries it as an [Activate](../actions/Activate.md) action and a
[CastingTimeOptionsReq](../prompts/CastingTimeOptionsReq.md) with one row of
type `CastingTimeOptionType_Specialize`.

## Rules grounding

Specialize is a digital-only mechanic with no Comprehensive Rules entry. It is
activated only as a sorcery. A card with specialize has five other versions,
one for each color, each with its own name and abilities. The change is
permanent and stays with the card in every zone.

## Surfaces

| Surface | Entity pages |
|---|---|
| Activation | [Activate](../actions/Activate.md) with the card's specialize ability |
| Color choice | [CastingTimeOptionsReq](../prompts/CastingTimeOptionsReq.md) with a `CastingTimeOptionType_Specialize` row |
| Discard | Not established; see [Open points](#open-points) |
| New version | The permanent's card object |

Each card's specialize ability has the base ability `254`.

## Activation lifecycle

1. The player submits `Activate` for the specialize ability. The ability goes
   on the stack.
2. A `CastingTimeOptionsReq` with `promptId` `23` follows. It has one required
   `CastingTimeOptionType_Specialize` row:

   | Field | Value |
   |---|---|
   | `grpId` | The specialize ability. |
   | `affectedId` | The ability on the stack. |
   | `affectorId` | The creature. |
   | `selectNReq` | The color choice, below. |

3. The row's `selectNReq` chooses exactly one color: `minSel` and `maxSel` are
   `1`, `listType` is `SelectionListType_StaticSubset`, `staticList` is
   `StaticList_CardColors`, and `sourceId` is the creature. `ids` lists only
   the colors the player can pay for with a card in hand.
4. The inner prompt has `promptId` `157` and five `Cost` parameters of type
   `PromptId`, one for each color in white, blue, black, red, green order. Each
   names the `grpId` of the version for that color, whether or not the color is
   offered.

## Sibling shapes

| Mechanic | Difference from specialize |
|---|---|
| [PowerUp](PowerUp.md) | Also a one-time improvement of a creature, but the card stays the same card. |
| Transform | Turns the card to its other printed face, and back; specialize has five versions and no way back. |

## Contract

- <a id="Specialize.request"></a>**Specialize.request.** *(provisional)* The
  color choice `MUST` be a `CastingTimeOptionsReq` with one required
  `CastingTimeOptionType_Specialize` row whose `grpId` is the specialize
  ability and whose `selectNReq` chooses exactly one value from
  `StaticList_CardColors`.
- <a id="Specialize.payable-colors"></a>**Specialize.payable-colors.**
  *(provisional)* `ids` in the color choice `MUST` list only colors for which
  the player has a card to discard.
- <a id="Specialize.versions"></a>**Specialize.versions.** *(provisional)* The
  inner prompt `MUST` name the five versions in five `PromptId` parameters, in
  white, blue, black, red, green order.

## Open points

- Is the card to discard chosen through
  [PayCostsReq](../prompts/PayCostsReq.md), and before or after the
  mana is paid?
- How is the change shown when the ability resolves: a new `grpId` on the same
  instance ID, or a new object?
- Which row keeps the chosen version when the card changes zone?

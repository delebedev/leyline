---
summary: "Transient start and completion of a scry or surveil arrangement, with the resolving source and deciding seat."
entity: annotation/MultistepEffectStarted
---
# MultistepEffectStarted and MultistepEffectComplete

These rows mark the library arrangement within the resolving spell or ability.

## Fields

| Field | Role |
|---|---|
| `affectorId` | The resolving spell or ability instance. |
| `affectedIds` | The single seat that arranges its library. |
| `SubCategory` | The integer effect kind. Scry uses 15 and surveil uses 11. |

## Contract

- <a id="MultistepEffectStarted.identity"></a>**MultistepEffectStarted.identity.**
  Both transient rows `MUST` name the same resolving instance, deciding seat,
  and `SubCategory`.
- <a id="MultistepEffectStarted.before-group"></a>**MultistepEffectStarted.before-group.**
  When a [GroupReq](../prompts/GroupReq.md) starts a scry or surveil resolution,
  `MultistepEffectStarted` `MUST` follow `ResolutionStart` in the GSM before
  the request.
- <a id="MultistepEffectStarted.completion"></a>**MultistepEffectStarted.completion.**
  `MultistepEffectComplete` `MUST` be in the frame that applies the chosen
  arrangement, before the matching `ResolutionComplete` if it shares that
  frame. A follow-up order request still belongs to the arrangement.

Observers can receive the bracket without receiving a GroupReq. Learn uses its
own subcategory and workflow. See [Learn](../mechanics/Learn.md).

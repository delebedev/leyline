---
summary: "ModifiedLife annotation: a player's life total changed; signed amount, the object that changed it, and where the row sits beside damage and resolution rows."
entity: annotation/ModifiedLife
---
# ModifiedLife

## Meaning

`ModifiedLife` reports that a player's life total changed, by the signed
amount in `life`: positive for a gain, negative for a loss. It is the
client's signal to update the life total and to show what changed it.

## Rules grounding

Life changes through damage dealt to a player (CR 120.3a), through spells and
abilities that make a player gain or lose life (CR 119.3), through lifelink
(CR 702.15b), and through costs that pay life (CR 119.4). Each of these has
an object behind it: the damage source, the spell or ability, the creature
with lifelink, or the spell or ability whose cost was paid.

## Variants

Transient only. A row is never restated or retired.

## Fields

| Field | Role |
|---|---|
| `affectorId` | What changed the life total: the damage source, the resolving spell or ability instance, the creature whose lifelink damage gained the life, the spell or ability whose cost paid it, or, for life paid as a land enters, the replacement row's `affectorId` (see below). |
| `affectedIds` | The player, as a one-element list holding the seat number. |
| `life` | The signed change. |

## Identity model

`affectedIds` holds a seat number, not an instance ID. `affectorId` is an
instance ID. A resolving spell is named by its stack ID, the same ID its
`ResolutionStart` names; an ability by its ability instance ID; a creature
dealing combat damage by its battlefield ID. A spell or ability whose cost pays life is
named by the ID it has on the stack while it is cast; a mana ability whose
cost pays life, by its mana ability instance ID. A damage source is named
by the ID it had when it dealt the damage, as `DamageDealt` names it, even when
it leaves the battlefield in the same GSM.

For example, Sign in Blood makes the target draw two cards and lose two
life. The loss names the spell on the stack even if drawing those cards
triggers another ability. Any damage from that trigger has its own source.

Damage and the resulting life loss can have different magnitudes.
With Bloodletter of Aclazotz doubling the loss, a hit for two can produce
one loss of four naming the attacker. The hit still reports two damage.

When two creatures with lifelink each deal one combat damage to a player,
a single loss of two can name the first damage source. Each gain of one
names its own creature. The two gains follow the damage and loss. The seat
in each gain is the player receiving life.

When the player is offered the
payment of a land that enters unless its controller pays life, the payment's
row carries the `affectorId` of that offer's
[ReplacementEffect](ReplacementEffect.md) row
(`ReplacementEffect.etb-payment-affector`).

## Lifecycle

The row appears in the GSM where the life total changes. For damage, it
follows the `DamageDealt` rows for that player, and a loss is preceded by a
[SyntheticEvent](SyntheticEvent.md) row of `type` `1`. For an effect, it sits
inside the resolution, between `ResolutionStart` and `ResolutionComplete`.
For a cost, it sits in the GSM where the cost is paid, after the
row that creates its affector, and a [SyntheticEvent](SyntheticEvent.md) row
of `type` `1` with the same `affectorId` precedes it. Life paid to a mana
ability sits inside that ability's bracket, before its
`AbilityInstanceDeleted`. For life
paid as a land enters, nothing resolves: the row sits in the GSM that moves
the land onto the battlefield.
[Annotation ordering](../stream/annotation-ordering.md) owns the order within
the GSM.

## Sibling shapes

[DamageDealt](DamageDealt.md) reports the damage; `ModifiedLife` reports its
effect on the life total, and a player who can't lose life gets the first
without the second. A player whose total is 0 or less loses the game (CR 704.5a)
unless an effect says otherwise; `LossOfGame` reports that loss when the game ends.

## Contract

- <a id="ModifiedLife.affector"></a>**ModifiedLife.affector.** A
  `ModifiedLife` row `MUST` carry a nonzero `affectorId`: the object that
  changed the life total, or, for a land's pay-life entry offered to the
  player, the replacement row's `affectorId`.

## Open points

- Does any life change other than a land's pay-life entry name a
  replacement effect rather than an object?
- When do multiple hits on one player produce separate loss rows?
- Which object names life paid for an activation whose other cost part
  prompts first, such as Warren Soultrader (`Pay 1 life, Sacrifice another
  creature`)? When the life is paid while the sacrifice is still being asked,
  the ability instance does not exist yet: the row could name the source
  permanent or wait for the instance. Settling it needs an activation with a
  life cost and a second, prompting cost part.

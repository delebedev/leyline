---
summary: "Bounded protocol contracts verified on acceptance scenario output, generic mutation rejection, and checker regressions."
read_when:
  - "running or extending protocol conformance checks"
  - "deciding which lifecycle assertions can replace duplicate session tests"
---
# Protocol conformance

The acceptance run verifies authored YAML protocol obligations over the GRE stream
each scenario emits. Every file under [`conformance/contracts/`](../conformance/contracts/)
names an acceptance `scenario`. [`AcceptanceSuitesTest`](../engine/src/acceptanceTest/kotlin/leyline/acceptance/AcceptanceSuitesTest.kt)
runs each scenario once and then checks each of its contracts as a separate test,
`<suite> — <id> — contract: <name>`, against the messages that run produced. `<suite>`
is the suite file name. A contract test is skipped when its scenario test did not complete.
A contract that fails to load, or names an unknown suite or scenario, fails as its own
`contract file: <file>` test. Extended runs it within
`just test-acceptance`, and JUnit output lives under `engine/build/test-results/testAcceptance/`.
`just test-conformance` runs only the scenarios that contracts name.

Current contracts cover:

| Scenario | Protocol obligations |
|---|---|
| `warmup/attack-main2` | Offered and selected attacker identity, recipient, tap and attacking state, combat damage and second-main continuation. |
| `combat-warmup/lifelink-pair` | Two one-point hits, a combined loss, then a separate gain for each attacker. |
| `mechanics-warmup/learn-lesson` | Cram Session owns its four-life gain. |
| `mechanics-warmup/learn-discard-only` | Without a Lesson, Learn asks once with prompt `149`, over the one card in hand, and allows continuing. |
| `combat-warmup/block-trade` | Offered and selected blocker relationship, reciprocal combat damage and independently ordered graveyard identity chains. Two contracts share one execution. |
| `combat-warmup/instant-before-attack` | No action request between the main phase and the attackers request when an instant is the only thing to play. |
| `core-actions/opponent-land-play` | Opponent seat attribution and the played land's battlefield identity. |
| `core-actions/counterspell-response` | Visible priority reference, offered hand identity, stack target binding, countered target retirement inside resolution and ordinary resolving-spell exit. Two contracts share one execution. |
| `core-actions/signet-spell-response` | Active response while the opponent spell is on the stack, seed and filter taps, white mana from the filter paying for that response, and countered-spell retirement. |
| `core-actions/signet-spell-response-no-seed` | No response request between the opponent cast and its damage when the filter's only seed source is tapped. |
| `force-of-negation/alternative-cost` | Competing cast offers, selected hand payment identity, accepted alternative cost and marker, no Island tap or mana payment, and the targeted spell's move to exile. |
| `force-of-negation/normal-cost` | Printed cast payment from each of three tapped Islands, exact payment amounts and consumer identity, and no alternative-cost marker. |
| `warmup/land-spell-face` | Land offer and play identity, stackless mana-source activation and consumer binding, cast and resolution framing, source and target identity, exact damage count and typed detail values, object reallocation, target-row retirement. |
| `mechanics-warmup/reconfigure-attach-unattach` | Ability and targeting order, target-group cardinality and bounds, prompt flags, source binding, submitted target identity, target-row retirement, attach payment and action, source-owned attachment/layer resolution, and a repeated attach opening a new ability instance without renaming the ended one. |
| `cost-selection-warmup/lavamancer-exile` and `cost-selection-warmup/escape-satyr` | On the same board, both payments take two cards. Only Satyr's Cunning asks for two other cards and names the escaping spell on the stack. |
| `cost-selection-warmup/marshal-exile` | Graveyard Marshal asks for one creature card and offers two candidates with a land also in the graveyard. |
| `cost-selection-warmup/escape-glimpse-of-freedom` | The five-card escape cost keeps its exact instruction and bounds. |
| `delve-payment-demo/delve-cruise-bolt` | The delve selection has a neutral instruction even with a maximum of seven. |
| `cost-selection-warmup/fountainport-bell` | Swamp pays for the Bell activation before the sacrifice. The draw belongs to that activation and the mana ability stays off the stack. |
| `cost-selection-warmup/sacrifice-source-cost` | Evolving Wilds taps before sacrifice. Its activation keeps the prior source through the search, puts the chosen land onto the battlefield tapped and retires the link. |
| `mechanics-protocol/blossoming-sands` | The land enters tapped under a new identity. Its entry trigger owns the life gain during resolution and names the battlefield land through retirement. |
| `mechanics-protocol/evoke-mulldrifter` | Selected paid cost, entry trigger parent, draw count, sacrifice resolution and identity, and marker lifetime. |
| `modal-warmup/heraldic-banner-static-choice` | Heraldic Banner introduces its layer after resolution completes and before the same object enters the battlefield. |
| `mechanics-protocol/enchantment-count-hallowed-haunting` | Pacifism keeps its stack ID through resolution and attaches to the targeted creature after battlefield entry. |
| `mechanics-protocol/loyalty-oath-after-second-use` | Both Veil grants restore one use on the same planeswalker. The last grant follows the second Veil activation and retires with the third loyalty activation. |
| `mechanics-protocol/loyalty-oath-before-second-use` | Applying Oath earlier allows the count to rise to two on the same planeswalker and return to one after the next activation. |
| `mechanics-protocol/llanowar-elves-mana` | Creature-source binding, activation and tap order, payment detail types, source and spell-consumer identity, accepted cast, exact payment and retirement counts. |
| `mechanics-protocol/investigate-novice-inspector` | The creature keeps its spell ID as it enters and becomes the parent of a distinct investigate trigger. The trigger creates the Clue and retires. Trigger-source row introduction and retirement, token parent and source identity, resolution framing. |
| `mechanics-protocol/ability-word-void` | Shock targets a creature and deals lethal damage. The spell resolves, its target row retires and the creature moves under a state-based action. |
| `mechanics-protocol/same-name-tokens-wurmcoil-engine` | The dies trigger names the battlefield instance at the transfer. Its two tokens share a name and a parent and carry different definitions. |
| `mechanics-protocol/boast-usher-of-the-fallen` | Activation identity, exhaustion keys and remaining uses, token parent and source identity, resolution and ability retirement. |
| `modal-warmup/shock-land-temple-garden` | Optional prompt source and incoming identity, life payment, land-entry identity and replacement-row retirement. |
| `modal-warmup/pay-three-life-land-shatterskull` | A land entry that costs 3 life asks for 3 life, and the payment names the same replacement identity. |
| `chosen-mana/lush-portico-white` | A land with two basic land types offers one mana ability per type, and neither offer names the land's printed trigger. |
| `modal-warmup/charming-prince-flicker` | A modal entry trigger's mode-request instance named by the target request, the selecting and submitted targets and its resolution, with no second instance before it resolves. |
| `cost-selection-warmup/sacrifice-mana-source` | A mana ability that sacrifices another creature: one activation bracket naming the source, the sacrificed creature's identity change and `Sacrifice` transfer inside it by the activation, the action, two `ManaPaid` rows naming the spell, and the activation's retirement. |
| `cost-selection-warmup/sacrifice-after-target` | A targeted activated ability's instance named by its target request, kept through a sacrifice cost chosen after the target, and named by the submitted targets and its resolution, with no second instance before it resolves. Sacrificing another permanent adds no sacrifice link. |
| `graveyard/disturb-lunarch` | Graveyard cast, back-face resolution, and object identity across death and casting. |
| `mechanics-warmup/adventure-land-lifecycle` | The Adventure half of a land in hand: the offer names the hand card, costs the Adventure face and carries no ability, source or alternative cost; the accepted cast is recorded as `CastAdventure`. |
| `mechanics-warmup/omen-lifecycle` | Token creation, library destination after resolution, and object reallocation. |
| `siege/zendikar-defeat-cast` | Battle identity, Defense counter type and detail types, exact add/remove deltas, the persistent count, and its row's deletion when the last counter goes, with no row counting zero. |
| `mechanics-protocol/ability-word-delirium-metalcraft` | One seat-named row per name for Delirium and Metalcraft, listing every source card, with no `AbilityGrpId`; Delirium lists the graveyard's card types (a land). |
| `mechanics-protocol/sorin-look-top` | A top card looked at in the owner's own library reaches that owner as a private Library object before the optional reveal that names it. |
| `mechanics-protocol/linked-exile-returns` | Separate-return and temporary exile markers, host and exiled object identities, and display persistence. |
| `mechanics-protocol/delayed-exile-return` | Delayed return exile marker and display retirement when the permanent returns. |
| `mechanics-protocol/reckless-impulse-permission` | One play permission per exiled card with the original spell identity, retained until the granted permission expires. |
| `mechanics-protocol/druid-class-levels` | Reached Class levels on the same permanent, replacement at level 3, and retirement when the Class leaves. |
| `mechanics-protocol/ability-created-effects` | `sourceAbilityGRPID` on the effect rows of an activated pump, an activated keyword grant, a landfall pump and a prowess pump equals each ability's `ResolutionComplete` `grpid`; a pump spell's row has none. |
| `mechanics-protocol/keyword-counter` | A flying counter's `CounterAdded`, and its one `AddAbility` and `Counter` row carrying the flying grant and the game's first counter identity, with no `LayeredEffect` row. |
| `mechanics-protocol/case-gateway-express-lifecycle` | Solve progress and reset on one row, trigger identity, solved effects, and exactly one solve trigger within the threshold-to-resolution window. |
| `mechanics-protocol/warp-quantum-riddler` | Delayed holder source and parent identity, pending-row update, exile reallocation, ability and row retirement, and later exile-cast permission, option lifetime and entry draw. |
| `mechanics-protocol/daynight-roundtrip-cathar` | Battlefield identity and reciprocal runtime face identities across the night transformation. |
| `mechanics-protocol/discover-hidden-courtyard` | Exile offer and stack reallocation identity, Discover ability binding, absence of casting options before acceptance, and option-row lifetime through resolution. |
| `mechanics-protocol/foretell-depart-the-realm-lifecycle` | Accepted special action, runtime ability binding, face-down reason, persistent suppression identity, later cast option and targeting, return view and identity, and stack-row retirement. |
| `mechanics-protocol/granted-abilities-emblem-and-aura` | One land with an ability from an emblem and one from an Aura: two `Activate` offers in one request, each naming the land and its own ability and slot. |
| `mechanics-protocol/koh-chosen-card-abilities` | One `AddAbility` row on Koh for the chosen exiled card's trigger, naming Koh as source, that card as origin and its printed `grpid`; the next choice replaces the row. |
| `mechanics-warmup/cycling-activate` | Offered hand ability identity, exactly one accepted activation, discard cost, draw inside resolution, and no premature retirement. |
| `mechanics-protocol/saga-origin-final-sacrifice` | Final lore count, same-frame chapter completion, retirement, source reallocation and sacrifice identity. |
| `mechanics-protocol/stock-up-bottom-order` | Resolution begins before selection, exact selection bounds, Put transfers, bottom-order domain and source, and no repeated selection. |
| `resolution-choice/alter-reality-color-words` | Complete color list for the replaced word, then a restricted card-color list holding exactly the four other colors for the replacement, from the same source. |
| `search-owner/own-revealed-split` | Cultivate's split of its revealed lands as one single-pick choice with the split prompt naming the spell and no unfiltered list. |
| `resolution-choice/draw-up-to-two` | "Draw up to two cards" is asked as `ChooseAnyAmount` with a maximum of two, not as an X. |
| `card-name/spyglass-look-then-name` | A hand looked at before a card is named: private `RevealedCard` views for the chooser in the state the name request follows, their retirement after the answer, and no public reveal rows. |
| `resolution-choice/extort-paid` | One declinable payment and a life gain naming the extort trigger on the stack, with no yes/no question while the trigger is there. |
| `resolution-choice/rals-dispersal-search-zones` | One zone choice over the searcher's library and graveyard zone IDs, with no per-zone yes/no question. |
| `optional-interactions/optional-action-recipients` | An optional action whose prompt names a card lists that card as its one recipient; one whose prompt names a count lists none. |
| `resolution-choice/swampcycling-search-prompt` | A swampcycling search carries the prompt of a search for a Swamp card (`3926`). |
| `resolution-choice/sylvan-ranger-search-prompt` | Sylvan Ranger asks for a basic land (`1065`). One persistent reveal names a newly created public view in the result update. |
| `mechanics-protocol/ordered-modal-trigger` | A modal trigger the game ordered with another is shown on the stack in the state its mode request follows, and the request names that instance. |
| `modal-warmup/goblin-cratermaker-cancel` | A modal activated ability is shown on the stack in the state its mode request follows, and the request names that instance. |
| `mechanics-protocol/tireless-provisioner-landfall` | A trigger that chooses while it resolves keeps one stack object: its choice request names it and no second Ability object is created before it resolves. |
| `mechanics-protocol/three-trigger-order` | Elvish Visionary’s trigger keeps one ID and parent through Pending, the choice, Stack and retirement. The trigger-order request fields (outer prompt `23`, `TriggeredAbility`/`Stacking`, `Dynamic`, instance IDs, `minSel` 1, `maxSel` 3), and one request when the automatic answer orders the abilities. |
| `selection-cardinality/discard-unless-type-refused` | One hand selection with `minSel` 1 and `maxSel` 2 for a discard-unless-type effect, the same selection asked again after a refused answer, and one discard. |
| `mechanics-protocol/prepared-prudent-fateseer` | A prepared copy whose spell other creatures also carry: the designation names it, its parent is the prepared creature, its spell face is known in exile and the same on the stack, and the cast ends the designation. |
| `mechanics-protocol/ward-tax` | Ward trigger identity, source-row lifetime, and no premature ability retirement. |
| `storied/no-story-control` | Balin, Loremaster's discard then draw: every `Discard` transfer precedes the first `Draw` transfer in the same message. |
| `mechanics-warmup/shuffle-self-and-redraw` | Gandalf, Wandering Wizard's shuffle then draw: the `Put` into the library, the `Shuffle` that retires its ID, and the draws, in that order inside one resolution. |
| `monarch/monarch-changes-hands` | The monarch's gain inside the resolution, one persistent row and one emblem that keep their identities as the title moves to the opponent and back, the end-step draw and combat damage triggers parented to the emblem, and no loss row. |
| `phasing/kaito-cycle` | The announcement of a turn names the seat whose turn starts and comes after a beginning-phase row and before the untap step; natural phase-in follows the untap row and precedes the untaps and upkeep. |

Scenario YAML owns gameplay intent. Contract YAML owns protocol expectations;
Kotlin interprets the contracts. Changing an emitted field requires checking its protocol meaning
before changing the expectation. A green gameplay scenario alone does not justify
loosening a protocol assertion.

The default emitted-stream validator rejects a message that repeats an earlier
`msgId` on the validated seat's stream (`Messages.msgid-unique`). It does not
require delivery order to follow `msgId`, and skips messages without one.

It also rejects turn information that names a phase outside cleanup without
saying what comes next (`Messages.next-step`); the order itself is checked by
`NextPhaseAndStepTest`.

The default emitted-stream validator also rejects duplicate persistent annotation IDs,
duplicate persistent deletion IDs, and emission/deletion overlap within one GSM.
It permits repeated IDs across messages, including mutable row updates and Full
or Undo baselines. Unknown deletions are not hard failures: a projection batch
can create and retire a row before its first viewer-visible emission. Cross-message
lifetime and reuse of retired IDs remain outside this packet-local check. Scenario
contracts retain their distinct lifecycle and gameplay assertions.

The default stream validator also checks ordinary spell identity transitions:
`CastSpell` from Hand to Stack and `Resolve` from Stack to Graveyard, when both
zones are known. Each transfer requires a distinct `ObjectIdChanged` pair before
its affected identity, retirement from active zone lists, and final destination
membership. Public destinations require a matching object row. Limbo may retain
old or intermediate identities, hidden destinations need no visible row, and
same-frame chains defer projection checks only with an ordered successor pair
and a later transfer from the current destination. Other transfer
families and shuffle-only identity changes remain outside this check.

The default validator also enforces annotation order. `AnnotationOrdering`
rejects a frame `AnnotationOrderEnforcer` would reorder, which covers
`AnnotationOrdering.identity-first`, and a frame whose ordering rules
contradict each other (form a cycle), which the enforcer leaves in its
original order in live play. It is stricter than the Contract where
`docs/protocol/implementation.md` lists the enforcer's divergences.
`PhaseFirst` places a frame's leading phase markers first
(`AnnotationOrdering.draw-block`). `ResolutionTransferOrdering` keeps each
resolution's effect transfers inside its own `ResolutionStart` and
`ResolutionComplete` and its stack exit after them
(`AnnotationOrdering.resolution-bracket`,
`ResolutionComplete.before-resolve-transfer`).

`InvariantCheckerTransitionTest` covers malformed pairs, ordering, retirement and projection
with valid Limbo, hidden and chained controls. The Lightning Bolt contract replay
also rejects altered cast pairs and destination projection. `OmenLifecycleTest`
relies on this default check for distinct cast identity and pair ordering, while
retaining its companion, first-annotation, shuffle and gameplay
obligations. The Omen interaction contract owns the resolution bracket, token
cardinality and required transfer emission.

Runtime card and ability identifiers use the Forge catalog. Contracts relate
those identifiers within one interaction rather than pinning catalog-dependent
numbers. Casting options omit an absent cost or permission field. Paid Evoke, Warp alternative casts and foretold casts carry only the selected cost; other established alternative-cost routes retain both fields. A targeted alternative cast publishes its selected option on announcement and retains that row through target submission. Stable protocol values, detail keys, counts, and ordering are explicit.
Paid Evoke and ordinary combat trade lifecycle checks share their acceptance scenarios with these contracts. The ordinary-cost Evoke regression, combat accumulator checks, and distinct combat transport and strike controls remain local.

This suite proves the listed interactions, not catalog-wide identity parity or
live-client presentation.

The existing normal `MatchDoorMulliganFlowTest` workload also calls
`ProtocolContract.verify` with its test-resource London redraw/keep contract.
It verifies the seven-card redraw request, ordered Hand/Top and Library/Bottom
partition, ordered identity reallocation and Put transfer, and following playable
horizon. Its missing, duplicate, reversed and wrong-identity stream mutations
exercise the same matcher. Selected card membership and response correlation stay
with that workload. This is not a discoverable acceptance scenario: the canonical
scenario driver still starts by automatic keep or puzzle setup. Readiness,
competing waiters, interruption and cleanup remain separate mechanism tests.

Checker regression coverage is separate from the acceptance run.
[`ProtocolContractTest`](../engine/src/test/kotlin/leyline/testkit/ProtocolContractTest.kt)
runs pure parsing, matching and mutation-check regressions in the unit lane.

Each contract test also requires the contract to reject generic mutations of
the messages it accepted. For every bound event it removes that event, and for every
field the event pins in `fields` or `equals` it alters that field at its wire location.
Integers become `0`, or `1` when already `0`; enums take another value; messages are
cleared; a pinned `length` gains one element. Each `present` selector instead has its
field, list element or detail removed. A contract that still
accepts the altered stream fails. When the stream legitimately offers a second match,
list the mutation under `accepts` with a reason:

```yaml
accepts:
  - mutation: "drop target-prompt"
    reason: the target request is sent again after the selection with the same fields
  - mutation: "alter source raw.zoneId"
    reason: source names the card by any emission; a later emission binds the same instance
```

The accepted set must equal the listed set, so a listed mutation the contract now
rejects also fails. Adding a contract needs no Kotlin.

Keep mechanism, concurrency, cancellation, transport, and head presentation
tests. Remove a duplicate lifecycle test only after a contract proves every
distinct obligation that test protects.

A contract names its acceptance `scenario` (`suite` and `id`), `frames`,
and optional exact `counts`. Each frame requires its events in one emitted message.
Events preserve order within each repeated wire field and between messages.
Different fields have no relative order: persistent publications and deletion IDs
are separate lists even though both use the persistent lane. A later frame may
continue in the same message without reusing an already selected wire entry.
Multiple types on one annotation share that entry’s position.
An event matches `type`, optional `lane` and `op`, exact detail `keys`, typed
`fields`, positive `present` selectors, `equals` and `differs` references to earlier events, and
`contains` references whose value must appear in the selected list. `sameRow` relates persistent
row introduction and deletion. Field selectors support protobuf `raw` fields,
normalized `details`, `detailTypes`, identities, array indices, and `length`.
A list literal in `fields` matches in wire order; only `keys` compares as a set.
When order is not the obligation, pin `length` and bind elements with `contains`.
The normalized `gameStateId` is the GSM’s state identity or a separate GRE message’s
referenced state identity. Bind it with `equals` to correlate a prompt with its
preceding state without treating the two messages as one frame.
`present` requires each selector to resolve. For protobuf message fields it checks
field presence, so an explicitly present empty message satisfies the obligation.
Enum fields use their protocol names with protobuf collision suffixes removed.
Quote enum names such as `"No"` that YAML otherwise reads as booleans.
Unknown schema fields, invalid references, and explicit null entries fail loading. A missing event, contradictory value, or
incorrect count fails CI.
Counts cover the scenario's entire emitted stream. Matching selects one start;
subsequent events cannot skip a contradictory occurrence to accept a later valid copy.
An optional `where` selects an event using `fields` or `equals` when other
interactions emit the same type, such as multiple mana sources during payment.
The first selected event must satisfy its assertions. A later valid selected
event cannot hide an earlier contradictory one.

Optional `windows` constrain the stream strictly between two bound events.
`absent` forbids a matching event; `count` requires an exact nonnegative count.
`exists` requires at least one matching event inside the window. Earlier
nonmatching events are allowed, unlike a selected frame event whose contradictory
assertions fail immediately.
Patterns use the same typed fields and identity relations as stream counts.
`holds` requires a persistent row introduced or updated by its first anchor to
survive until the endpoint. Retirement at the endpoint is allowed. Boundaries
use message order and ordinal order within the same wire field. An interval with
same-message anchors in different fields is ambiguous and fails. A matching
candidate in an endpoint message’s different field also fails rather than being
silently excluded. Choose a bound witness on the relevant wire list when that
list’s exact boundary is the obligation. Snapshot disappearance also breaks a
hold, including disappearance at its endpoint message.
Use `{id: lifetime, retires: link, at: complete}` when membership must end in
the message that carries an event. The first removal of the bound row must be
in that message, by explicit deletion or omission from a full replacement.
Require `op: delete` separately if an explicit deletion is part of the contract.
Unknown, equal, or backwards anchors and malformed clauses fail loading.

```yaml
windows:
  - id: no-early-retirement
    after: created
    before: retired
    absent: {type: AbilityInstanceDeleted, equals: {affectedIds: created.affectedIds}}
  - id: source-holds
    holds: source
    until: source-retired
```

The prompt lane supports `DeclareAttackersReq`, `DeclareBlockersReq`, `SelectTargetsReq`, `OptionalActionMessage`, `SelectNReq`,
`OrderReq`, `ActionsAvailableReq`, `IntermissionReq`, `MulliganReq`, `GroupReq`, `CastingTimeOptionsReq`, `SearchReq`, `NumericInputReq`, and `PayCostsReq`. Their full protobuf payload remains
available through `raw` selectors. The `state` selector exposes the GSM payload
only on events from that message. It is absent from prompt events; `gameStateId`
binds their reference to the corresponding state publication. The `Action` type uses `lane: action` and
`op: offer` for each active action in `ActionsAvailableReq`. Its `raw` selectors
address that action directly. Inactive actions do not become offer events.

Persistent rows become inactive at explicit deletion or omission from a Full
snapshot. Full omission changes membership without producing a selectable
`delete` event or satisfying a deletion count. A later emission of that row is a
new `create`, while repeated explicit deletions retain their last-known identity
for counting. Publication of an already active ID is an observable `update`,
even when its content is unchanged or it is republished in a Full snapshot. The target, trigger-source, and replacement contracts require one
creation, no updates, and one deletion for their selected row.

Start with [`lightning-bolt.yaml`](../conformance/contracts/lightning-bolt.yaml)
or [`rabbit-battery-target-selection.yaml`](../conformance/contracts/rabbit-battery-target-selection.yaml).
Add one bounded interaction at a time and bind it to an existing scripted scenario.

The Quantum Riddler exile-cast definition checks cast permission, stable battlefield identity, the entry draw bracket, and row lifetimes across updates. Entry-trigger creation shares the spell-resolution update before the trigger resolves.

The Sylvan Ranger contract checks the searcher's stream. `HumanMatchFlowTest`
checks the other seat independently. Lay of the Land publishes a Forest view
in the update that moves the card. Demonic Tutor also moves a card but
publishes neither a reveal view nor lasting opponent knowledge.

Foretell's immediate face-down row cleanup remains an implementation regression
in `ForetellLifecycleTest`; the contracts own cast identities and offers.
Warp's contracts own the delayed-exile and subsequent cast flow. Its scoped
`TemporaryPermanent` exclusion remains an implementation check on the same
scripted stream. `WarpLifecycleTest` retains the two-mana and regular-cost controls.

Saga countered chapters and simultaneous two-lore triggers remain local regressions.
`SagaFinalChapterTest` also retains exact lore progression, pre-response sacrifice
absence, historical chapter parent and gameplay continuation. Cycling keeps exact
hand and graveyard count changes and its cache-cleared identity regression locally.

## Life gain

Run `just acceptance-scry combat-warmup lifelink-pair`. At second main the
attacker has 22 life and the defender has 18. Totals alone would miss a
wrong source. The contract checks one gain for each attacker after the
two hits and the combined loss. `BlockerDamageOrderTest` also binds gains
of different amounts to the battlefield IDs of blockers that die.

For comparison, `resolution-choice/extort-paid` checks the ability instance
and `mechanics-warmup/learn-lesson` checks the resolving spell.
`mechanics-protocol/lightning-helix-life` orders a spell's damage, loss and
gain, and `mechanics-protocol/fight-lifelink-dies` binds the gain of a
creature that dies in a fight to its battlefield ID.
`mechanics-protocol/cat-gator-enters` does the same when the creature's own
trigger deals the damage, and `mechanics-protocol/firebrand-granted-lifelink`
when the creature was sacrificed for the ability and its lifelink was granted.
`DamageLifeOwnershipTest` separates a gain unrelated to combat. Keep the
loss and gain in effect order inside the same resolution.

## Life loss

The stream check `modified_life_affector` rejects a missing source on
every transient life change. To distinguish a wrong source from a missing
one, compare the stack object with the loss in these scenarios.

| Scenario | What must match |
|---|---|
| `core-turns/lethal-spell` | Lightning Bolt owns both the hit and the loss of three before the match result. |
| `combat-warmup/bloodletter` | Two damage from Bloodletter causes one loss of four naming that attacker. |
| `optional-interactions/kederekt-consecutive-optional-actions` | Sign in Blood owns the loss of two even though Kederekt Parasite later deals one damage. |
| `resolution-choice/life-bid-raise` | Pain's Reward still owns the loss of fourteen after bidding. |
| `resolution-choice/extort-paid` | The extort ability owns the opponent's loss of one as well as the gain. |

`DamageLifeOwnershipTest` checks the source of each seat's combined loss
and its cue. Damage that leaves life unchanged cannot own that loss.
A two-damage hit followed by a loss of four must produce one loss of
four with the same source. A separate life event remains separate.
A pain land's damage while it pays for a spell belongs to the land, not
to the spell's cost; `PainLandPaymentTest` casts with Caves of Koilos.

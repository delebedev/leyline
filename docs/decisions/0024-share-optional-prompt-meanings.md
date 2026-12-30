---
summary: "ADR: Publish optional prompt meanings from the table that chooses their wire IDs."
read_when:
  - "adding an optional prompt with a count or a recipient"
  - "generating a prompt decoder for an embedded client"
---
# ADR 0024 - Share optional prompt meanings

## Status

Proposed.

## Context

Forge tells the bridge that a player may gain five life. The bridge chooses a
prompt ID and sends the amount as a parameter. For one life the ID itself
carries the amount. A client that writes its own questions must recover the
same distinction. The wire labels both a count and a card in the second
position as a numeric `CardId`.

## Decision

Publish [the catalog](../../engine/prompts.json) with the engine source.
Gradle generates Kotlin when compiling the engine. A client can generate
its own lookup from the same file at its pinned revision. No runtime
download, database or parser is required.

- `ids` names wire values. Several requests can use the same number, for
  example 23. Some names refer to nested prompt parameters. A name alone
  says nothing about how to display a question.
- `optionalAction` maps decision names to entries in `ids`. Only this
  request's lookup must be reversible. Each participating ID has one meaning
  within the family.

A counted decision maps `fixed` amounts to names. An optional `variable`
entry takes a positive amount in parameter two. Drawing three cards uses
that parameter. Paying three energy has no matching entry, so the bridge
leaves the specific question absent. A `recipient` entry takes a card
in parameter two, also identified by the request. A `plain` entry, such
as discarding your hand, needs no second argument.

`OptionalActionPrompts` determines which question applies to Forge's
decision. `PromptChoices` keeps conditional selection by ability and
graveyard filter in Kotlin. The client resolves names from the viewer's
projection and owns wording, button labels and layout.

## Alternatives

An independent client table can drift when the encoder changes. Parsing
Kotlin declarations makes a client release depend on source formatting.
A second description on each message would leave consumers to reconcile
two answers. These examples can all use the existing wire format.

## Consequences

Both generators reject unknown references, unsupported shapes and ambiguous
optional IDs. Coordinate new shapes across generators before updating a pin.
Clients can adopt decision names gradually and retain the ordinary optional
action and responses for unknown IDs or inconsistent arguments.

[Three optional triggers](../../data/puzzles/optional-prompt-catalog.pzl)
exercises a fixed amount, a recipient and a variable amount in one turn.
[Discard and mill](../../data/puzzles/optional-discard-and-mill.pzl)
pairs a plain cost on cast with a fixed amount when the creature enters.

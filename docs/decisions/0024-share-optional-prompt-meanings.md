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

Keep one small, typed [catalog](../../engine/src/main/kotlin/leyline/bridge/interaction/OptionalPromptCatalog.kt)
per request family that needs it. Start with life gain and sacrifice in
`OptionalActionMessage`. The property name is the decision key. The constructor
states how to interpret the arguments.

- `Counted` maps fixed amounts to IDs. The variable ID takes a positive
  amount in parameter two and has no recipient.
- `Recipient` names the card in parameter two. The request identifies the
  same card as its recipient. Resolve its name from the viewer's projection.

The encoder reads those declarations directly. A consumer can generate the
inverse at its pinned revision, as it does for granted keywords. Scope the
lookup to the request family. Other requests can use the same ID for
different purposes. Keep translations, button labels and layout in the client.

## Alternatives

An independent client table can drift when the encoder changes. Adding a
second description to each message would leave consumers to reconcile two
answers. Both examples can be decoded from the existing request. A fact the
request cannot express would need its own design.

## Consequences

The declarations are a build input. Keep one property per decision and
coordinate changes to the two constructor shapes with consumers. Generation
should reject unrecognized declarations and duplicate IDs. A client that
encounters an unknown ID or inconsistent arguments can still present the
original optional action and its ordinary responses.

[Three optional triggers](../../data/puzzles/optional-prompt-catalog.pzl)
exercises a fixed amount, a recipient and a variable amount in one turn.

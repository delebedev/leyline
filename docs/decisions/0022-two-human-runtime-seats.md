---
summary: "ADR: One embedded match owns the Forge game and exposes one GRE stream per human seat."
read_when:
  - "changing two-human match admission, projection, or reconnect"
  - "embedding a Leyline game for two players"
---
# ADR 0022: Two Human Runtime Seats

## Status

Accepted. Extends [ADR 0018](0018-runtime-embedding-boundary.md).

## Context

An embedding host can route input and output for two participants while one
Forge game advances. Each participant needs a seat's private game state and an
independent connection lifecycle.

## Decision

One in-process runtime owns the game, both controller adapters, and both GRE
connections. The host supplies both decks and binds a byte stream to each
seat. Connect and gameplay messages must match that binding. The host owns
participant authentication and the association between a participant and a
runtime seat.

The two controllers retain distinct action and choice bridges, priority
policy, sessions, and viewer cursors. They share one Forge rules loop, event
journal, and sequence allocator. A cut with a decision projects it for the
chooser and projects the other human's view without the request. Each viewer
can see their own cards and public information.

A guest can detach while keeping the game. A new GRE handshake reinstalls its
session and sends a full seat-projected state with a fresh identity for any
pending decision. A closed runtime shuts down the Forge game and both
connections. The opening die roll selects the starting player automatically.

## Consequences

The runtime owns both complete decks and the Forge state. A host can inspect
them. A separately hosted participant receives only its projected GRE stream.
Embedding hosts decide how to route bytes, retain a runtime during a transport
outage, and end or restore a game if the hosting process goes away.

## Alternatives Considered

- Independent engines would require deterministic agreement on input order and
  would expose hidden state to both engine hosts.
- A shared projection stream would force the host to reconstruct and redact
  private objects and choices outside the engine.

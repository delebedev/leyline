---
summary: "ADR: One embedded match owns the Forge game and exposes one GRE stream per person, for two to four people."
read_when:
  - "changing admission of matches between people, projection, or reconnect"
  - "embedding a Leyline game for several players"
---
# ADR 0022: Human Runtime Seats

## Status

Accepted. Extends [ADR 0018](0018-runtime-embedding-boundary.md).

## Context

An embedding host can route input and output for several participants while one
Forge game advances. Each participant needs a seat's private game state and an
independent connection lifecycle.

## Decision

One in-process runtime owns the game, every controller adapter, and one GRE
connection per person. The host supplies a deck for every seat, names the seats
that people play, and binds a byte stream to each of those. The remaining seats
are Forge's AI. Every mix takes the same start path, and seat 1 is always a
person unless the AI plays every seat and the host only watches. A duel has two
seats; a Commander table has up to four. Connect and gameplay messages must
match that binding. The host owns participant authentication and the association
between a participant and a runtime seat.

Each person's controller retains its own action and choice bridges, priority
policy, session, and viewer cursor. They share one Forge rules loop, event
journal, and sequence allocator. A cut with a decision projects it for the
chooser and projects every other person's view without the request. Each viewer
can see their own cards and public information.

A guest can detach while keeping the game. A new GRE handshake reinstalls its
session and sends a full seat-projected state with a fresh identity for any
pending decision. A closed runtime shuts down the Forge game and all
connections. With more than one person, the opening die roll covers every seat
and its winner starts automatically, person or AI.

## Consequences

The runtime owns every complete deck and the Forge state. A host can inspect
them. A separately hosted participant receives only its projected GRE stream.
Embedding hosts decide how to route bytes, retain a runtime during a transport
outage, and end or restore a game if the hosting process goes away.

## Alternatives Considered

- Independent engines would require deterministic agreement on input order and
  would expose hidden state to every engine host.
- A shared projection stream would force the host to reconstruct and redact
  private objects and choices outside the engine.

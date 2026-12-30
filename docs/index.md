---
summary: "Index of Leyline architecture, operational guides, principles, and retained architecture decisions."
read_when:
  - "finding the canonical document for a system, workflow, or decision"
  - "reviewing documentation ownership or stale cross-references"
---
# Leyline Docs Index

## System

- [`architecture.md`](architecture.md) — current modules, runtime ownership,
  interaction cuts, projection, and delivery
- [`bridge-threading.md`](bridge-threading.md) — current cross-thread invariants
  and transitional ownership
- [`forge-api-concepts.md`](forge-api-concepts.md) — stable Forge concepts used
  by engine adapters

## Testing and operation

- [`logging.md`](logging.md) — runtime diagnostic event contract and output
  policy
- [`ai-solved-acceptance.md`](ai-solved-acceptance.md) — turning direct
  Forge-AI puzzle solutions into backend-neutral scripted suites
- [`puzzle-harness.md`](puzzle-harness.md) — direct puzzle state, history-sensitive
  setup, and Full-state boundaries
- [`protocol/README.md`](protocol/README.md) — the GRE protocol reference:
  the shared [identity model](protocol/model/identity-and-zones.md), the
  [message stream](protocol/stream/messages.md), contracts for
  [game objects](protocol/object_types/README.md),
  [actions](protocol/actions/README.md),
  [designations](protocol/designations/README.md),
  [mechanics](protocol/mechanics/README.md), prompts and annotations, and
  the [implementation map](protocol/implementation.md)
- [`protocol-conformance.md`](protocol-conformance.md) — bounded protocol
  obligations over deterministic scenarios and their CI lane
- [`simclient-iteration.md`](simclient-iteration.md) — fixed-seed failure
  classification and reproduction loop
- [`local-client-setup.md`](local-client-setup.md) — local native-client setup
- [`copilot-endpoints.md`](copilot-endpoints.md) — local control endpoints that
  propose, consult on, or realize a pending prompt's response

## Principles

- [`principles-design.md`](principles-design.md) — code structure and dependency
  direction
- [`principles-documentation.md`](principles-documentation.md) — documentation
  ownership and lifecycle

## Decisions

All ADRs remain part of the decision history, including superseded decisions.

- [`0001`](decisions/0001-prompt-interaction-planners.md) — callback-specific
  prompt interaction planners
- [`0002`](decisions/0002-targetinghandler-interaction-lifecycles.md) — split
  interaction handling by lifecycle
- [`0003`](decisions/0003-actionmapper-action-family-boundaries.md) — action
  mapper family boundaries
- [`0004`](decisions/0004-bundle-and-request-builder-boundaries.md) — bundle and
  request-builder responsibilities
- [`0005`](decisions/0005-cost-decision-semantic-plans.md) — superseded cost
  semantic-plan design
- [`0006`](decisions/0006-single-backbone-core-and-heads.md) — superseded
  native-and-web-head ownership
- [`0007`](decisions/0007-displayed-cost-and-controller-contexts.md) — displayed
  cost and non-interactive controller scopes
- [`0008`](decisions/0008-forge-zone-operation-context.md) — ordered zone-operation
  context
- [`0009`](decisions/0009-reuse-forge-human-cost-decisions.md) — shared Forge
  human cost decisions
- [`0010`](decisions/0010-bind-priority-actions-at-projection-source.md) — bind
  executable actions at projection source
- [`0011`](decisions/0011-preserve-ability-definition-identity.md) — stable
  ability-definition identity
- [`0012`](decisions/0012-bind-prompt-routes-once.md) — bind prompt routes once
- [`0013`](decisions/0013-finalize-annotation-frames-once.md) — finalize transient
  annotation frames once
- [`0014`](decisions/0014-command-yield-engine-boundary.md) — partially
  superseded command/yield boundary
- [`0015`](decisions/0015-functional-core-imperative-shell.md) — functional
  projection core and imperative Forge shell
- [`0016`](decisions/0016-drive-headless-through-match-port.md) — route
  in-process drivers through the match-connection port
- [`0017`](decisions/0017-autonomous-proof-ownership.md) — separate prompt
  decisions from proof execution
- [`0018`](decisions/0018-runtime-embedding-boundary.md) — ownership around one
  embedded Leyline runtime
- [`0019`](decisions/0019-stack-instance-lifetimes.md) - stack instance lifetimes
  across selection, cancellation and nested resolution
- [`0020`](decisions/0020-mana-payment-ownership.md) - ownership of mana production
  and subsequent spending
- [`0021`](decisions/0021-damage-at-object-lifetime.md) - damage identities and
  state-based transfers within one projection
- [`0022`](decisions/0022-two-human-runtime-seats.md) - two to four human seats
  in one embedded match runtime
- [`0023`](decisions/0023-contain-one-card-priority-listing-faults.md) - a fault
  listing one card's abilities lists none in a match and fails tests
- [`0024`](decisions/0024-share-optional-prompt-meanings.md) - share optional prompt meanings with embedded clients

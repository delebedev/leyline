---
summary: "Give stack abilities typed projection keys and retire them at the end of each invocation."
read_when:
  - "changing stack identity allocation, targeting, cancellation or retirement"
  - "choosing the owner of a nested resolution"
---
# ADR 0019 - Give each stack invocation its own lifetime

## Status

Accepted for stack abilities. [ADR 0011](0011-preserve-ability-definition-identity.md)
covers the stable definition that several invocations can share.

## Context

A player activates an ability, selects a target, cancels and tries again.
The second selection needs a fresh instance. The source permanent can be
unchanged. Forge can also copy the first ability between targeting and
stack admission, when the client needs the *same* instance.

The former registry recognized ability keys by a range of integers. Forge
allocates ability IDs across games. Once its counter passed the assumed
boundary, a finished ability could keep its binding and a later activation
could reuse an ID the client had already removed.

## Decision

Keep the client ID an integer. Inside the projection, distinguish a Forge
card, a stack ability keyed by its Forge ability ID and the fallback for a
stack entry without that ID. The fallback uses the source in its own key
type. Preserve the same client instance across staging and admission by
aliasing the keys of the same invocation.

```text
target selection -> staged instance -> admitted copy -> resolution
                          |                                  |
                       cancel                               end
                          +---- release ended aliases -------+
```

The projection compiler knows which entries remain live across viewers.
It releases eligible forward bindings for ended instances while keeping
reverse lookup available for references to the old instance. A new lookup
can then allocate a fresh ID. The source card has its own lifetime.

Carry the executing stack entry across a blocking choice. A spell cast
during resolution can become the new top while the original ability
still owns the resolution. Attribute completion to that executing entry.

A typed key says which kind of object it names, not whether the caller
picked the right one. For a question, `AskingAbility` decides that once
from Forge's stack: an ability on the stack, a trigger being put there, or
no ability, only a card. It cannot be built from an ID, and a trigger being
put there must be staged before a request can name it. Label choices of
modes and effects, dungeon choices and outside-game choices use it. Other
static choices, such as a color or tap or untap, name only the card, and other prompt families still
carry a raw Forge ability ID.

## Consequences and alternatives

A larger numeric reservation postpones the collision. Renumbering every
copy would break in-progress targeting. Sorting the resulting annotations
cannot recover a missing creation or move an effect to the right owner.
The cost of typed keys is that producers must identify which kind of object
they mean. The source fallback still cannot distinguish simultaneous
anonymous invocations from the same source.

## Regression checks

- `InstanceIdRegistryTest` and `StagedActivationHoldTest` cover disjoint keys,
  cancellation, both viewers and allocation beyond the former boundary.
- `LabelledModeChoiceTest` covers what a question names in each case.
- `TokenLeaveTriggerTest` covers an ability that outlives its source.
- `CascadeDiscoverProjectionTest` distinguishes the executing trigger from
  a spell cast while it resolves.

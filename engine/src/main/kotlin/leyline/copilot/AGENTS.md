# copilot

Forge's AI decides; the copilot passes its answer on.

- A fix corrects the rebuilt board (`SnapshotHydration`, `SnapshotStackImport`) or the translation between Forge and
  the prompt (`ForgeAiPolicy`, `PromptDecisionAdvisor`), so that Forge's AI gives its own answer.
- Add no strategy, ranking, arithmetic or card knowledge of our own.
- When Forge's AI has no answer, return a plain legal default with source `PromptDecisionSource.Default`.
- Bad play by Forge's AI is not a copilot fault. A crash or hang in it is a Forge fault: fix it in `forge/`.
- One exception exists: the main phase 2 safeguard, `ForgeAiPolicy.chooseMain2ProactivePermanent`. Do not add another.

Decision and reasons: [ADR 0017](../../../../../../docs/decisions/0017-autonomous-proof-ownership.md).

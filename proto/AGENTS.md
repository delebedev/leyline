# gre-proto

Generated GRE schema module.

- When updating upstream, migrate callers to the current schema without preserving compatibility with removed types or fields.
- Do not edit `src/main/proto/messages.proto`; edit `rename-map.sed` and run
  `just sync-proto` from the repository root.
- The opt-in embedded `GameObjectInfo` extensions start at 50001: `forgeCounters`
  carries counters without a native GRE type; `forgeFirstTurnControlled` is present
  only when Forge sets that flag on a battlefield object whose GRE sickness bit is unset.

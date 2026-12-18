# leyline

Local playtesting server built around a native-client protocol head and Forge (open-source rules engine). Provides reusable domain, engine, GRE, draft, and in-process match-runtime modules for embedding.

- **Depends on:** forge (engine submodule — game bridges, bootstrap) — never reverse the dependency
- **Server mode:** `just serve` (local-only)

**Engineering stance:** playable behavior first, then protocol fidelity, then broader conformance. Preserve correctness at the shipped seam; do not gold-plate unproven edges.

**Use runtime logs and client-visible failures as primary debugging evidence.**

## Agent Policy

**IMPORTANT: These rules are non-negotiable. Follow them exactly.**

- **NEVER commit to main.** Always branch + PR. Prefer `feat/<topic>`, `fix/<topic>`, or `refactor/<topic>` unless the active tool requires another prefix.
- **Delivery authority.** Implementation requests authorize task branches/worktrees, scoped commits, non-destructive pushes, PR creation, and in-scope CI repair. Ordinary implementation ends at a review-ready PR; reviews and audits remain read-only unless fixes are requested.
- **Merge authority.** “Ship it”, “land it”, or “fix and merge” authorizes merging the identified task after required checks and review findings are handled. An explicitly authorized recurring workflow may grant the same authority. “Let me look”, “prepare a PR”, or another review hold blocks merging and auto-merge until explicitly released. Silence is never approval; deliver the PR without repeatedly asking to merge.
- **Decision boundaries.** Resolve routine implementation choices. Ask for materially different product outcomes, scope or access expansion, destructive loss of work/data, or unapproved spending/operational impact. Shared state alone is not a blocker. Preserve unrelated work; isolate it rather than stopping.
- **Deployment.** Merge authority does not imply production deployment authority. Check automatic release/deployment effects before merging and proceed only when covered by the request or standing service policy.
- **Plan proportionally.** Use visible task tracking for architectural decisions, changes touching 3+ files, or work with multiple viable approaches. Obvious local fixes do not need ceremony.
- **Re-plan on repeated failure.** After two failed attempts with the same hypothesis, state the evidence, change the hypothesis or approach, and continue. Stop only at the decision boundaries above or a genuine external blocker.
- **Autonomous bug fixing.** Given a bug report: just fix it. Logs → errors → failing test → resolve. Zero hand-holding.
- **Ship the feature, not just the code.** Before PRing, ask: "Does this work end-to-end from the user's perspective?" Tests green ≠ feature complete. "Pre-existing" is not an excuse when YOU created the context where it matters. "Follow-up" is not appropriate for gaps that make the feature non-functional. Trivial blockers (< 5 min) ship with the feature, not after.
- **Elegance balance.** Non-trivial changes: pause and ask "is there a more elegant way?" Skip for simple obvious fixes.
- **Learn from corrections.** Fold durable corrections into the relevant doc or local workflow note. Don't keep a public catch-all lessons log.
- **Comments describe the present.** State current behavior and intent; leave refactor history and dated context to Git.
- **Ralph PRs get labeled.** Add `--label ralph` to `gh pr create` in ralph-loop sessions.

## Modules

```
app/            Composition root — LeylineMain, local control server, management server, seed DB.
domain/         Domain model, services, repository ports.
engine/         Forge bridge + GRE match-session engine. See engine/AGENTS.md.
native/         Native-client head; packages account/frontdoor/matchdoor. Protocol leaf.
```

Other dirs: `bin/`, `docs/`, `forge/` (engine submodule), `gradle/`, `just/`, `proto/`.

## Build & Run

```bash
just bootstrap    # fresh clone/worktree → submodules → forge install → build → hooks
just hooks-install # enable repo-tracked git hooks for this clone
just build        # gradle: proto-sync + compile + jar
just serve        # start server (restart after code changes — JVM holds old bytecode)
just fmt          # apply Kotlin formatting (spotless/ktlint). Pre-push runs fmt-check only, doesn't auto-apply.
```

**End-to-end local client runs require a small amount of local setup.** See `docs/local-client-setup.md`.

**Worktrees need `just bootstrap` before anything else** — they don't share submodule checkouts, but forge jars are cached globally (`~/.cache/leyline/forge-m2/`) so `mvn install` is skipped if another worktree already built the same forge commit.

**Tests run on the installed Forge jars, not the `forge` checkout.** Every Kotlin compile checks that the jars were built from the checked-out pin and its local changes (`gradle/scripts/forge-jars.sh`). `just test-one`, `test-many`, `test-debug` and `acceptance-scry` link jars another worktree already built for that commit, or stop with the command to run; the gates and suites run `just install-forge` themselves.

**Remove a worktree with `just worktree-rm <branch|path>`**, from another checkout: it refuses while the worktree or a submodule holds uncommitted, untracked, unpushed or stashed work. Never `git submodule deinit` a worktree: submodule registration is shared by every worktree.

**Set work aside as a `wip` commit or a `git diff --no-color` patch, never `git stash`:** every worktree of a clone shares one stash list, so a `pop` can apply another worktree's changes. Prove a test fails on the base in a throwaway `git worktree add --detach <path> <base>`.

**Git hooks are repo-tracked.** `just bootstrap` installs them automatically unless the clone already has a custom hook path. Run `just hooks-install` to explicitly select the repository hooks.

## Testing

Kotest FunSpec (JUnit Platform). Engine test guidance lives in
`engine/src/test/kotlin/leyline/AGENTS.md`.

- `just test-one <ClassName> [module]` — single class; defaults to `engine`
- `just test-many "<ClassA> <ClassB>" [module]` — several classes in one run (space-separated, one string)
- `just test-gate` - run the full gate at meaningful integration boundaries and before publishing a change. Local commits use focused checks.
- `just test-integration` — risky engine changes
- `just test-acceptance` — puzzle-backed scripted acceptance suites
- During iteration, start with tests for the affected classes and expand to the changed modules as needed.

## Debugging

- **Logs:** `logs/leyline.log` (read this, don't pipe server output)
- **Local control API:** `:8090` exposes puzzle control, best-play queries, and full-state injection. Loopback-only by default; use maintained CLI/recipes rather than adding ad hoc endpoints. See `DebugServer.kt` KDoc.

## Reference

- **Architecture:** `docs/architecture.md`, `docs/forge-api-concepts.md`, `engine/AGENTS.md` (engine adapter internals).
- **Local setup notes:** `docs/local-client-setup.md`
- **Code review:** before reviewing any change, read `REVIEW.md`. It defines what blocks a merge, what not to report, and how to check the PR description's claims. Pull requests are reviewed by `andon-review[bot]`: one thread per finding, a summary comment and the check `andon / review`.
- **Agent rules:** Read matching subtree `AGENTS.md` files. Before Forge-facing engine work, read `docs/forge-api-concepts.md` and the nearest bridge guidance. For build/bootstrap work, inspect the owning `justfile` recipe and `gradle/scripts/` helper before changing behavior.

## Documentation

- **Read selectively.** Run `just docs` from the repository root to list all docs with summaries, or `just docs <filter>` to search by path/summary. Use it before setup or debugging work; read files whose `read_when` frontmatter matches your current task. `docs/index.md` has curated navigation.
- **Update stale authorities in the same PR.** Put local contracts in owning KDoc. Change `architecture.md` when boundaries, ownership, or major flows change; a behavior fix alone does not require an architecture edit. Choose the affected authority using `docs/principles-documentation.md`.
- **Principles:** `docs/principles-design.md` (code structure), `docs/principles-documentation.md` (how to document).
- **Integrity before merge on doc-heavy PRs:** `just docs-lint` (verify cross-references) and `just docs-orphans` (find unlinked files).

## Puzzles

Primary deterministic acceptance fixture. `.pzl` files define exact board states — minimal cards, one win path, forced mechanics.
Read `docs/puzzle-harness.md` before starting fixtures from exile, face-down state, prepared/plotted/foretold/adventured state, or any other history-sensitive state.
Read `docs/ai-solved-acceptance.md` when converting a direct Forge-AI puzzle solution into scripted acceptance YAML.

Proof ownership: `MatchFlowHarness` executes YAML acceptance; simclient owns
synthetic Playthrough discovery and fixed-seed reproduction; the live client
reuses the same scripted intent; Copilot/Pilot measures autonomous robustness;
conformance compares protocol fidelity. Forge AI is an upstream rules-engine solver or
autonomous advisor, not the acceptance executor.

- `just puzzle <file>` — set puzzle via debug API (hot-swaps if in match, queues for next local AI match)
- `just puzzle-check <file>` — mandatory before committing a fixture the live client loads (missing grpId = NPE); session tests and acceptance resolve any Forge card (`docs/puzzle-harness.md`)
- `./gradlew :engine:testAcceptance -PacceptanceSuites=<suite> -PacceptanceScenarios=<scenario>` — run one acceptance YAML scenario
- `POST :8090/api/puzzle?file=<name>` — runtime API (GET returns current, POST with no params clears)

Routine fixes use focused tests, applicable headless acceptance or conformance, and required CI. CI runs Gate and Extended on every pull request push. Require autonomous client/browser gameplay, full-game runs, and proof videos only when explicitly requested or when implementing substantial new functionality, such as a new mechanic, prompt family, or player interaction lifecycle. Small corrections to existing mappings and flows complete at the deterministic proof layer. Apply this scope during PR preparation, review, and landing. Ground public acceptance claims in repository-local tests, fixtures, puzzles, and docs.

## Public Repo — Content Rules

Every commit is public. **IMPORTANT: Violating these rules exposes the project legally.**

- **No third-party proprietary data.** Never commit external service responses, vendor databases, or user data. Test fixtures must use synthetic or project-generated data.
- **No private research repo references.** Don't link to, quote paths from, or reference external private repos.
- **No personal infra details.** No hardcoded IPs, hostnames, or absolute paths. Use `~/` or relative paths.
- **Tone: local playtesting tool.** Prefer "protocol implementation" or "local client-compatible server".
- **Interop data is fine.** grpIds, set codes, CmdType numbers, loc keys — functional protocol identifiers.

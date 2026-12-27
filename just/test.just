# Test recipes
# Imported by justfile — all variables available from parent.

# single test class, engine by default (e.g. `just test-one ShouldStopEvaluatorTest`)
# Resolve the source file first so missing and ambiguous class names fail before
# Gradle combines filters. The fully-qualified selector also remains stable when
# similarly named specs are added in another package.
[group('test')]
test-one class module='engine':
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"
    {{_forge_jars_ensure}}
    fqcn=$(gradle/scripts/resolve-test-fqcn.sh "{{class}}" "{{module}}" "{{project_dir}}")
    ./gradlew :{{module}}:test --tests "$fqcn"

# single test class with stdout/stderr visible, engine by default (e.g. `just test-debug BiteDownTest`)
[group('test')]
test-debug class module='engine':
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"
    {{_forge_jars_ensure}}
    fqcn=$(gradle/scripts/resolve-test-fqcn.sh "{{class}}" "{{module}}" "{{project_dir}}")
    ./gradlew :{{module}}:test --tests "$fqcn" -Pverbose

# several test classes in one run, space-separated, engine by default
# (e.g. `just test-many "PackageLayeringTest HandlerConstructorContractTest"`)
# Repeated fully-qualified --tests flags provide Gradle's native OR semantics;
# source resolution keeps every requested class independently validated.
[group('test')]
test-many classes module='engine':
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"
    {{_forge_jars_ensure}}
    args=()
    for cls in {{classes}}; do
        fqcn=$(gradle/scripts/resolve-test-fqcn.sh "$cls" "{{module}}" "{{project_dir}}")
        args+=(--tests "$fqcn")
    done
    ./gradlew :{{module}}:test "${args[@]}"

# Integration and pre-publication gate covering docs, formatting, detekt, unit tests, board tests and coverage in all modules
# Docs lint and ktlint first, stopping at the first failure; then detekt and the
# tests in one Gradle run that reports both.
[group('test')]
test-gate: test-gate-lint test-gate-tests

# gate static checks without compilation: docs references, ktlint
[group('test')]
test-gate-lint: docs-lint
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"
    # Warn if pre-push hooks aren't installed — silent skip means CI failures
    # surprise you instead of being caught locally in ~15s.
    if [ "$(git config --get core.hooksPath || echo)" != ".githooks" ]; then
        echo "⚠  pre-push hooks not installed — run 'just hooks-install' to enable fmt-check/detekt/docs-lint pre-push" >&2
    fi
    ./gradlew ktlintCheck

# gate detekt and tests: unit + board (all modules) with coverage
# One Gradle run, so detekt's type resolution and the tests share one compilation;
# --continue keeps a detekt finding from cancelling the tests.
[group('test')]
test-gate-tests:
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"
    {{_forge_jars_install}}
    ./gradlew -PforceTests --continue \
        detektMain detektTest \
        :test \
        :domain:test \
        :engine:testGate \
        :native:test
    ./gradlew \
        :domain:jacocoTestReport \
        :engine:jacocoTestReport \
        :native:jacocoTestReport

# engine integration tests (boots engine per fork — run after risky engine changes)
# Forked JVMs run test classes in parallel; each fork boots its own card DB
# (~4s) and keeps Forge's static state (MyRandom et al.) isolated, unlike
# in-process kotest parallelism which races on it. Fork count defaults to
# ~cores/4 (gradle-side); pass a number to override.
[group('test')]
test-integration forks='':
    {{_forge_jars_install}} && cd "{{project_dir}}" && ./gradlew -PforceTests -PintegrationForks={{forks}} :engine:testIntegration :engine:jacocoTestReport

# puzzle-backed scripted acceptance suites
[group('test')]
test-acceptance:
    {{_forge_jars_install}} && cd "{{project_dir}}" && ./gradlew -PforceTests :engine:testAcceptance

# authored protocol contracts: only the acceptance scenarios that contracts name
[group('test')]
test-conformance:
    {{_forge_jars_install}} && cd "{{project_dir}}" && ./gradlew -PforceTests :engine:testAcceptance -PacceptanceContracts=true

# one scripted acceptance path with a local diagnostic trace
[group('test')]
acceptance-scry suite scenario:
    {{_forge_jars_ensure}} && cd "{{project_dir}}" && ./gradlew -PforceTests :engine:testAcceptance -PacceptanceSuites={{suite}} -PacceptanceScenarios={{scenario}} -PacceptanceScry=true

# Forge-catalog probes: real Forge card scripts, no card database or test fixtures
[group('test')]
test-forge-catalog:
    {{_forge_jars_install}} && cd "{{project_dir}}" && ./gradlew -PforceTests :engine:testForgeCatalog

# sim-client E2E suite — synthetic GRE log generation, drives full games (slow)
[group('test')]
test-simclient:
    {{_forge_jars_install}} && cd "{{project_dir}}" && ./gradlew -PforceTests :engine:testSimClient

# strict simclient matrix: the gate decks at seed 1 plus gate puzzle rows, every strict
# finding judged against the checked-in known-gaps lists
[group('test')]
simclient-gate decks='data/simclient/simclient-gate-decks.txt':
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"
    decks=$(awk '/[^,[:space:]]/' "{{decks}}" | paste -sd, -)
    : "${decks:?empty deck list}"
    {{_forge_jars_install}}
    SIMCLIENT_PUZZLE= SIMCLIENT_DECKS="$decks" ./gradlew :engine:simclient --args="--seeds 1 --strict --policy greedy --card-catalog forge --max-turns 20 --known-gaps data/simclient/known-prompt-option-gaps.txt --known-gaps data/simclient/known-gaps.txt --known-gaps data/simclient/known-annotation-detail-keys.txt --also-puzzles mystical-teachings-flat-search,off-main-adventure-instant-offer,off-turn-door-unlock-offer,patchwork-banner-static-choice,unaffordable-plot-offer --no-exclude-cards-file --out-dir {{project_dir}}/engine/build/simclient-gate"

# Three small-deck Commander games with a person in every seat, at fixed seeds
[group('test')]
simclient-people-gate:
    {{_forge_jars_install}} && cd "{{project_dir}}" && ./gradlew :engine:simclient --args="--strict --card-catalog forge --people-games data/simclient/people-gate.txt --out-dir {{project_dir}}/engine/build/simclient-people-gate"

# Every <shards>th real-deck game of data/simclient/people-nightly.txt, from line <shard>, at <seed>
[group('test')]
simclient-people-nightly seed shard="1" shards="1":
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"
    {{_forge_jars_install}}
    out="$PWD/engine/build/simclient-people-nightly"
    mkdir -p "$out"
    grep -v '^#' data/simclient/people-nightly.txt | awk -v shard={{shard}} -v shards={{shards}} '(NR - shard) % shards == 0' > "$out/games.txt"
    echo "Leyline $(git rev-parse HEAD), seed {{seed}}, game lines {{shard}} of {{shards}}"
    ./gradlew :engine:simclient --args="--strict --card-catalog forge --seeds {{seed}} --people-games $out/games.txt --out-dir $out"

# Plays the fixed-seed matrix (greedy policy, Forge catalog, every data/decks deck,
# seed 1) on <base> in a temporary worktree and on the working tree, then lists
# the games whose logs differ with the first differing message of each.
# Exit 0: no game differs; 1: a game differs; 2: a run failed.
# Output: engine/build/seed-diff/{base,head}/ and one log per run.
# Without <base> it compares against the merge-base of HEAD and origin/main, so a
# later fetch that moves origin/main does not add that main's changes.
# Games whose fixed-seed logs differ between <base> and the working tree
[group('test')]
seed-diff base="":
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"
    if [ -z "{{base}}" ]; then
        sha=$(git merge-base origin/main HEAD)
        echo "seed-diff: base is the merge-base of HEAD and origin/main, $sha"
    else
        sha=$(git rev-parse --verify "{{base}}^{commit}")
        echo "seed-diff: base {{base}} is $sha; merge-base with HEAD is $(git merge-base "$sha" HEAD)"
        git merge-base --is-ancestor "$sha" HEAD || echo "seed-diff: warning: $sha is not an ancestor of HEAD, so its own changes count as differences; pass the merge-base to compare this branch alone" >&2
    fi
    out="$PWD/engine/build/seed-diff"
    tree="$(mktemp -d "${TMPDIR:-/tmp}/leyline-seed-diff.XXXXXX")/base"
    if [ -d "$out" ]; then trash "$out"; fi
    mkdir -p "$out"
    trap 'git worktree remove --force "$tree" >/dev/null 2>&1 || true; rmdir "$(dirname "$tree")" 2>/dev/null || true' EXIT
    run() { echo "seed-diff: playing the matrix on $2"; just _seed-matrix seed-diff "$1" "$out" "$2" file; }
    echo "seed-diff: preparing $sha in $tree"
    git worktree add --detach "$tree" "$sha" > "$out/base-setup.log" 2>&1
    if ! (cd "$tree" && just bootstrap) >> "$out/base-setup.log" 2>&1; then
        echo "seed-diff: preparing the base failed; see $out/base-setup.log" >&2
        exit 2
    fi
    run "$tree" base
    run "$PWD" head
    python3 gradle/scripts/seed-diff.py "$out/base" "$out/head"

# Plays the seed-diff matrix on the working tree twice, each run in a fresh JVM:
# in file order, then in reversed order (order=same: file order again), and lists
# the games whose logs differ. A seeded game must not depend on the games its JVM
# played before it, so neither order changes any game.
# Exit 0: no game differs; 1: a game differs; 2: a run failed.
# Output: engine/build/seed-history/{first,second}/ and one log per run.
[group('test')]
seed-history order="reversed":
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"
    case "{{order}}" in reversed|same) ;; *) echo "seed-history: order must be reversed or same" >&2; exit 2 ;; esac
    out="$PWD/engine/build/seed-history"
    if [ -d "$out" ]; then trash "$out"; fi
    mkdir -p "$out"
    run() { echo "seed-history: playing the matrix ($1 run)"; just _seed-matrix seed-history "$PWD" "$out" "$1" "$2"; }
    run first file
    run second "{{ if order == "reversed" { "reversed" } else { "file" } }}"
    python3 gradle/scripts/seed-diff.py "$out/first" "$out/second"

# One run of the fixed-seed matrix for seed-diff and seed-history: every
# <dir>/data/decks deck (order=reversed: last first), greedy policy, Forge
# catalog, seed 1, built from <dir>. Output: <out>/<name>/ and <out>/<name>.log.
# Exit 2 when the run fails.
[private]
_seed-matrix tool dir out name order:
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{dir}}"
    decks=$(cd data/decks && ls *.txt | sed 's/\.txt$//')
    if [ "{{order}}" = reversed ]; then decks=$(printf '%s\n' "$decks" | awk '{ l[NR] = $0 } END { for (i = NR; i > 0; i--) print l[i] }'); fi
    if ! SIMCLIENT_PUZZLE= SIMCLIENT_DECKS="$(printf '%s\n' "$decks" | paste -sd, -)" ./gradlew :engine:simclient --console=plain \
        --args="--seeds 1 --policy greedy --card-catalog forge --max-turns 20 --continue-on-exception --no-exclude-cards-file --no-offer-diff --out-dir {{out}}/{{name}}" \
        > "{{out}}/{{name}}.log" 2>&1; then
        echo "{{tool}}: the {{name}} run failed; see {{out}}/{{name}}.log" >&2
        exit 2
    fi

# strict integration test for slice verification — bypasses gradle's test
# build cache (which serves stale PASS results when forge jar inputs match
# a prior cached run, hiding regressions across forge submodule pointer
# bumps). Asserts clean leyline + forge working trees and prints an input
# manifest so what's tested is observable, not assumed.
[group('test')]
slice-verify:
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"
    fail=0
    # Allow forge submodule pointer to differ from tracked (verification harnesses
    # bump it across forge SHAs). Forge working-tree cleanliness is checked
    # separately below.
    leyline_dirty=$(git status --porcelain | grep -v '^?? ' | grep -v ' forge$' || true)
    if [ -n "$leyline_dirty" ]; then
        echo "✗ leyline working tree dirty — commit (a wip commit is fine) or save a git diff patch first" >&2
        echo "$leyline_dirty" >&2
        fail=1
    fi
    forge_dirty=$(git -C forge status --porcelain | grep -vE '^\?\? \.m2-local(\.worktree)?($|/)' || true)
    if [ -n "$forge_dirty" ]; then
        echo "✗ forge submodule working tree dirty — commit or reset first" >&2
        echo "$forge_dirty" >&2
        fail=1
    fi
    if [ "$fail" = 1 ]; then exit 1; fi
    leyline_sha=$(git rev-parse HEAD)
    forge_sha=$(git -C forge rev-parse HEAD)
    edition_hash=$(shasum forge/forge-gui/res/editions/Secrets\ of\ Strixhaven*.txt forge/forge-gui/res/editions/Special\ Guests.txt 2>/dev/null | shasum | awk '{print $1}')
    deck_hash=$(grep -A6 'COMBAT_DECK = ' engine/src/test/kotlin/leyline/session/combat/CombatInteractionTest.kt | head -8 | shasum | awk '{print $1}')
    forge_version=$(grep '^forge = ' gradle/libs.versions.toml | cut -d '"' -f2)
    forge_gui_jar="forge/.m2-local/forge/forge-gui/${forge_version}/forge-gui-${forge_version}.jar"
    jar_hash=$(shasum "$forge_gui_jar" 2>/dev/null | awk '{print $1}' || echo "missing")
    echo "slice-verify input manifest:"
    echo "  leyline:        $leyline_sha"
    echo "  forge:          $forge_sha"
    echo "  edition-files:  $edition_hash"
    echo "  COMBAT_DECK:    $deck_hash"
    echo "  forge-gui jar:  $jar_hash"
    echo
    ./gradlew -PforceTests :engine:testIntegrationStrict --console=plain

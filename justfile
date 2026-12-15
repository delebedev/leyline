set shell := ["bash", "-euo", "pipefail", "-c"]

import 'just/java.just'
import 'just/lookup.just'
import 'just/tools.just'
import 'just/test.just'
import 'just/docs-lint.just'

project_dir  := justfile_directory()
classpath    := project_dir / "target/classpath.txt"
logback      := project_dir / "app/main/resources/logback.xml"
logback_cli  := project_dir / "app/main/resources/logback-cli.xml"
templates    := project_dir / "app/main/resources/arena-templates"
certs        := env("LEYLINE_CERTS", env("HOME", "/tmp") / "Library/Application Support/dev.leyline/tls")

# --- JVM flags (shared base + per-mode overrides) ---

_jvm_base    := "-Xms384m -Xmx1g -Dio.netty.tryReflectionSetAccessible=true --add-opens java.base/jdk.internal.misc=ALL-UNNAMED --add-opens java.base/java.nio=ALL-UNNAMED"
jvm_opts     := _jvm_base + " -Dlogback.configurationFile=" + logback
jvm_opts_cli := _jvm_base + " -Dlogback.configurationFile=" + logback_cli + " -Dlogback.statusListenerClass=ch.qos.logback.core.status.NopStatusListener"

# --- Java launch helpers ---

# Full classpath expression (shared by _java and _cli launch helpers).
# Module class dirs prepended so fresh classes take precedence over stale jars.
# Fixes: `just dev-build` (compileKotlin only) + CLI tools seeing old jar bytecode.
_module_classes := project_dir + '/engine/build/classes/kotlin/main:' + project_dir + '/engine/build/classes/java/main:' + project_dir + '/engine/build/resources/main:' + project_dir + '/domain/build/classes/kotlin/main:' + project_dir + '/domain/build/resources/main:' + project_dir + '/native/build/classes/kotlin/main:' + project_dir + '/native/build/resources/main:' + project_dir + '/build/classes/kotlin/main:' + project_dir + '/build/classes/java/main:' + project_dir + '/build/resources/main'
_cp := '"' + _module_classes + ':$classpath:' + project_dir + '/build/classes/kotlin/main:' + project_dir + '/build/classes/java/main:' + project_dir + '/build/resources/main"'

# Launch a server target on the resolved classpath. Ports come from leyline.toml
# and LEYLINE_* overrides only; nothing is injected and no processes are killed,
# so one worktree's server never terminates another's.
_java := 'classpath="$(< "' + classpath + '")"; "$JAVA_HOME/bin/java" ' + jvm_opts + ' -cp ' + _cp
# Read-only CLI (no server launch)
_cli  := 'classpath="$(< "' + classpath + '")"; "$JAVA_HOME/bin/java" ' + jvm_opts_cli + ' -cp ' + _cp

# --- TLS certs (provide custom cert/key or place them in the default local path) ---
_cert     := certs / "server-chain.pem"
_key      := certs / "server.key"
_cert_flags := 'cert_flags=(); if [ -f "' + _cert + '" ] && [ -f "' + _key + '" ]; then cert_flags=(--cert "' + _cert + '" --key "' + _key + '"); fi'
_forge_m2_setup := 'eval "$(' + project_dir + '/gradle/scripts/forge-m2.sh ' + project_dir + ')"'

# --- Build ---

# install forge engine jars from submodule (run after git submodule update)
[group('build')]
install-forge:
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"
    {{_forge_m2_setup}}
    echo "Forge checkout $forge_cache_mode; using cache: $forge_m2"
    cd "{{project_dir}}/forge"
    install_command=(mvn org.codehaus.mojo:flatten-maven-plugin:1.6.0:flatten install -Dmaven.repo.local="$forge_m2" -pl forge-core,forge-game,forge-ai,forge-gui -am -DskipTests -q)
    if [ "$forge_cache_mode" = "shared" ]; then
        python3 "{{project_dir}}/gradle/scripts/forge-install.py" "$forge_m2" "${install_command[@]}"
    else
        "${install_command[@]}"
    fi
    printf '%s\n' "$current_forge" > "{{project_dir}}/.forge-commit-installed"
    echo "Forge engine installed to $forge_m2"

# generate messages.proto from upstream submodule + rename map
[group('build')]
sync-proto:
    cd "{{project_dir}}" && ./gradlew syncProto -q

# auto-format Kotlin sources (ktlint-gradle, reads .editorconfig)
[group('build')]
fmt:
    cd "{{project_dir}}" && ./gradlew ktlintFormat -q
    @echo "fmt done."

# check formatting without modifying (CI)
[group('build')]
fmt-check:
    cd "{{project_dir}}" && ./gradlew ktlintCheck -q

# static analysis (detekt with type resolution — main + test source sets)
[group('build')]
lint:
    cd "{{project_dir}}" && ./gradlew detektMain detektTest

# report outdated dependencies
[group('build')]
deps-outdated:
    # The versions plugin requires isolated execution on Gradle 9.
    cd "{{project_dir}}" && ./gradlew dependencyUpdates -q --no-parallel --no-configuration-cache

# build performance profile (opens HTML report)
[group('build')]
build-profile:
    cd "{{project_dir}}" && ./gradlew classes --profile && open build/reports/profile/*.html

# compile proto + Kotlin (includes sync-proto + upstream check)
[group('build')]
build:
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"
    {{_forge_m2_setup}}
    # Runtime classpath entries are subproject jars, so refresh each one before launch.
    ./gradlew classes jar :domain:jar :engine:jar :native:jar
    echo "Build complete. Classpath: {{classpath}}"

# fast Kotlin-only compile
[group('build')]
dev-build:
    cd "{{project_dir}}" && ./gradlew compileKotlin -q && echo "dev-build OK"


# --- Dev ---

# continuous compile — watches *.kt, recompiles on change (no server restart)
[group('dev')]
dev-watch:
    cd "{{project_dir}}" && ./gradlew -t compileKotlin

# compile + serve + auto-restart on *.kt change
[group('dev')]
dev: check-java
    #!/usr/bin/env bash
    set -euo pipefail
    echo "Dev: compile → serve → watch *.kt → restart. Ctrl-C to stop."
    trap 'kill $(jobs -p) 2>/dev/null; exit 0' INT TERM
    while true; do
        ./gradlew compileKotlin -q
        just serve &
        fswatch -1 -r -e '.*' -i '\.kt$' "{{project_dir}}/src/main/kotlin"
        echo "--- change detected, rebuilding ---"
        kill $(jobs -p) 2>/dev/null; wait 2>/dev/null || true
    done


# --- Bootstrap ---

# install repo-tracked git hooks for this clone
[group('setup')]
hooks-install mode="force":
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"
    if [[ "{{mode}}" != "force" && "{{mode}}" != "preserve" ]]; then
        echo "Usage: just hooks-install [force|preserve]" >&2
        exit 2
    fi
    configured_path="$(git config --local --get core.hooksPath || true)"
    if [[ "{{mode}}" == "preserve" && -n "$configured_path" ]]; then
        echo "Git hooks already configured at $configured_path; preserving them."
        exit 0
    fi
    git config core.hooksPath .githooks
    chmod +x .githooks/pre-push
    echo "Git hooks installed."

# one-command setup: submodules → forge install → build → hooks
[group('setup')]
bootstrap:
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"

    echo "==> Checking prerequisites..."
    # Git submodules
    if [ ! -f forge/pom.xml ]; then
        echo "    Initializing git submodules..."
        forge_reference="$(
            git worktree list --porcelain |
            awk '/^worktree /{print substr($0,10)}' |
            while IFS= read -r wt; do
                [ "$wt" = "$PWD" ] && continue
                candidate="$wt/forge"
                if [ -f "$candidate/pom.xml" ]; then
                    # Reference clones need a complete object store; shallow
                    # submodules cannot seed another worktree reliably.
                    if git -C "$candidate" rev-parse --is-shallow-repository | grep -qx true; then
                        continue
                    fi
                    printf '%s\n' "$candidate"
                    break
                fi
            done
        )"
        if [ -n "${forge_reference:-}" ]; then
            echo "    Using local forge reference: $forge_reference"
            git submodule update --init --recursive --reference "$forge_reference" forge
            git submodule update --init --recursive proto/upstream
        else
            echo "    No non-shallow local forge reference found; trying shallow forge clone"
            if git submodule update --init --depth 1 forge; then
                :
            else
                echo "    Shallow forge clone failed; retrying full clone"
                git submodule deinit -f forge || true
                git submodule update --init forge
            fi
            git submodule update --init --recursive proto/upstream
        fi
    else
        echo "    Submodules OK"
    fi

    # Maven (needed for install-forge)
    if ! command -v mvn &>/dev/null; then
        echo "Error: maven not found. Install: brew install maven" >&2
        exit 1
    fi

    # The stamp binds locally installed Forge jars to the checked-out submodule.
    # Shared caches are commit-addressed; dirty Forge checkouts use an isolated repo.
    {{_forge_m2_setup}}
    installed_forge=""
    if [ -f .forge-commit-installed ]; then
        installed_forge=$(cat .forge-commit-installed)
    fi
    if [ "$forge_cache_mode" = "shared" ] && [ -f "$forge_m2/.install-complete" ]; then
        printf '%s\n' "$current_forge" > .forge-commit-installed
        echo "==> Forge already installed ($(echo "$current_forge" | head -c 8)) [shared cache]"
    elif [ "$forge_cache_mode" = "local" ] && [ "$current_forge" = "$installed_forge" ] && [ -d "$forge_m2/forge" ]; then
        echo "==> Forge already installed ($(echo "$current_forge" | head -c 8)) [local cache]"
    else
        echo "==> Installing forge engine..."
        just install-forge
    fi

    # Build (proto sync + compile + jars + classpath)
    echo "==> Building..."
    just build

    echo "==> Installing git hooks..."
    just hooks-install preserve

    echo ""
    echo "Bootstrap complete. You can now:"
    echo "  just test-gate     # run tests"
    echo "  just serve         # start server"
    echo "  just dev           # compile + serve + watch"

# --- Docs ---

# list docs with summary from YAML frontmatter (optional grep filter)
[group('docs')]
docs filter="":
    #!/usr/bin/env bash
    set -euo pipefail
    find docs -name '*.md' -o -name '*.yaml' | sort | while read -r f; do
      summary=$(awk '/^---$/{n++; next} n==1 && /^summary:/{sub(/^summary: *"?/,""); sub(/"$/,""); print; exit}' "$f")
      [ -z "$summary" ] && continue
      printf "%-50s %s\n" "$f" "$summary"
    done | { [ -n "{{filter}}" ] && grep -i "{{filter}}" || cat; }

# --- Data ---

# one-time: seed player.db from local starter data.
# Requires the client card database (LEYLINE_CARD_DB override or
# standard-location autodiscovery) to resolve deck card names.
[group('setup')]
seed-db: (_require classpath) check-java
    @{{_cli}} leyline.cli.SeedDb

# --- Sim-client (synthetic GRE log generation) ---

# Run the standalone simclient runner with CLI passthrough and ingest results
# into ~/.scry/games/.
#
# Card data defaults to the client database (LEYLINE_CARD_DB override or
# standard-location autodiscovery). Use --card-catalog forge for Forge Web.
# Deck names resolve as data/decks/<name>.txt basenames. Default matrix:
# forest-only,bears,mono-g-curve,mono-r-burn.
#
# Examples:
#   just simclient                                    # default matrix + ingest
#   just simclient --decks mono-r-burn --seeds 1..20
#   just simclient --puzzles bolt-face.pzl --seeds 7,13,42
#   just simclient --decks 'Deck A,Deck B' --seeds 1..5 --resume
#
# Output: engine/build/simclient/*.log + .meta.json (source: simclient).
# Logs are copied into ~/.scry/games/ so scry-ts (with --source simclient) can
# read them alongside other saved games.
[group('simclient')]
simclient *args="--ingest-scry":
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"
    src="engine/build/simclient"
    # Clear prior outputs so ingest only picks up the current run.
    if [ -d "$src" ]; then trash "$src"; fi
    ./gradlew :engine:simclient --args="{{args}}"

# Compare offered plays with Forge's ability enumeration, one state per card
# and zone. Prefer --cards-file for names with spaces or commas.
#
# Examples:
#   just offer-diff-pool --cards-file cards.txt
#   just offer-diff-pool --cards-file cards.txt --zones hand,graveyard --card-catalog forge
#   just offer-diff-pool --cards "Brightclimb Pathway;Jack-o'-Lantern"
#
# Output: engine/build/offer-diff-pool/results.jsonl + summary.json.
[group('simclient')]
[positional-arguments]
offer-diff-pool *args:
    #!/usr/bin/env bash
    set -euo pipefail
    # Gradle's --args splitter honours single and double quotes but no escapes, so each argument is wrapped
    # in whichever quote it does not contain; card names with apostrophes use double quotes.
    quoted=""
    for arg in "$@"; do
        if [[ "$arg" == *\"* ]]; then
            if [[ "$arg" == *"'"* ]]; then echo "offer-diff-pool: argument has both quote kinds: $arg" >&2; exit 2; fi
            quoted+=" '$arg'"
        else
            quoted+=" \"$arg\""
        fi
    done
    ./gradlew :engine:offerDiffPool --args="$quoted"

# Strict offer diff over the fixed card pool: fails on a gap
# data/offer-diff-pool/known-gaps.txt does not list, and on a listed gap that
# no longer reproduces. engine/build/offer-diff-pool/gaps.txt holds every gap
# the run found, in the known-gaps line format.
[group('simclient')]
offer-diff-gate:
    just offer-diff-pool --cards-file data/offer-diff-pool/cards.txt --card-catalog forge --known-gaps data/offer-diff-pool/known-gaps.txt

# Compare the mana payment estimate with the automatic payment for each play of each state of the
# card pool, on mana bases made by tapping parts of the board. The pool is cards.txt plus
# payment-cards.txt, so the payment parity sweep's cards are gated too. Fails on a disagreement
# that data/offer-diff-pool/affordability-known-gaps.txt does not list, and on a listed one that no
# longer reproduces. A play the estimate pays and the payment fails is offered and does nothing.
# Output: engine/build/affordability-pool/results.jsonl + summary.json + gaps.txt.
[group('simclient')]
affordability-gate:
    just offer-diff-pool --affordability --cards-file data/offer-diff-pool/cards.txt --cards-file data/offer-diff-pool/payment-cards.txt --card-catalog forge --known-gaps data/offer-diff-pool/affordability-known-gaps.txt

# Compare each offered play's auto-tap solution with the sources the automatic payment taps on
# the same state, for every card-pool state on several mana bases, and report the rows per verdict.
# Fails on an offered solution that is not the payment made, unless payment-known-gaps.txt lists it.
# Output: engine/build/payment-parity/results.jsonl + summary.json + gaps.txt (every non-agreement).
[group('simclient')]
payment-parity:
    just offer-diff-pool --payment-parity --cards-file data/offer-diff-pool/cards.txt --cards-file data/offer-diff-pool/payment-cards.txt --card-catalog forge --strict --known-gaps data/offer-diff-pool/payment-known-gaps.txt

# Take every offered play of each card-pool state to resolution: submit the play,
# answer every prompt from the request alone, pass until the stack is empty, then
# take the same play again and a follow-up play on what it created.
#   just play-probe --cards "Goblin Welder;Rushwood Grove"
#   just play-probe --states-file data/offer-diff-pool/play-states.txt --card-catalog forge
# Output: engine/build/play-probe/results.jsonl + summary.json + gaps.txt.
[group('simclient')]
[positional-arguments]
play-probe *args:
    #!/usr/bin/env bash
    set -euo pipefail
    # Same quoting as offer-diff-pool: each argument in whichever quote it does not contain.
    quoted=""
    for arg in "$@"; do
        if [[ "$arg" == *\"* ]]; then
            if [[ "$arg" == *"'"* ]]; then echo "play-probe: argument has both quote kinds: $arg" >&2; exit 2; fi
            quoted+=" '$arg'"
        else
            quoted+=" \"$arg\""
        fi
    done
    ./gradlew :engine:playProbe --args="$quoted"

# Strict play probe over the fixed card pool and its companion states: fails on a
# finding data/offer-diff-pool/play-known-gaps.txt does not list, and on a listed
# finding that no longer reproduces.
[group('simclient')]
play-probe-gate:
    just play-probe --cards-file data/offer-diff-pool/cards.txt --states-file data/offer-diff-pool/play-states.txt --card-catalog forge --known-gaps data/offer-diff-pool/play-known-gaps.txt

# Output: engine/build/catalog-parity/. Each load runs in its own JVM.
# Same fixed-seed frames after the FModel catalog load and the core-only load
[group('test')]
catalog-parity:
    ./gradlew :engine:catalogParity --console=plain

# --- Serve ---

# default dev mode: local FD + local MD. Ports and paths come from leyline.toml
# and LEYLINE_* overrides (for example LEYLINE_NATIVE_FD_PORT); no flags are
# injected, so TOML participates in the documented precedence.
[group('serve')]
serve: build check-java
    #!/usr/bin/env bash
    set -euo pipefail
    {{_cert_flags}}
    if [ ${#cert_flags[@]} -gt 0 ]; then
      {{_java}} leyline.LeylineMainKt "${cert_flags[@]}"
    else
      {{_java}} leyline.LeylineMainKt
    fi

# --- Packaging ---

# build self-contained archive (jlink JRE + JARs + card resources, no system Java needed)
[group('deploy')]
bundle:
    ./gradlew bundleArchive --no-daemon
    chmod -R u+rw build/bundle/ 2>/dev/null || true
    @ls build/dist/leyline-*.tgz build/dist/leyline-*.zip 2>/dev/null | head -1 | xargs -I{} echo "Archive: {}"

# --- Private helpers ---

[private]
_require file:
    @test -f "{{file}}" || { echo "Missing {{file}}. Run: just build" >&2; exit 1; }

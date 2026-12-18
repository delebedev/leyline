#!/usr/bin/env bash
# shellcheck disable=SC2154 # set by the eval of forge-m2.sh
# Are the Forge jars Gradle reads (forge/.m2-local, filled by `just install-forge`)
# built from the forge checkout? After a rebase, a pin change or local Forge edits
# they can lag behind it, and every build and test then runs on the old Forge.
#
# usage: forge-jars.sh <project-dir> <mode>
#   check    report only: exit 1 with the command to run when the jars are stale
#            (Gradle's checkUpstream task, before every Kotlin compile)
#   ensure   link the jars already installed for this checkout, then check
#            (focused test recipes: a reinstall takes minutes, so they stop instead)
#   install  link them, or run `just install-forge` when none are installed
#            (gates and suites, which take minutes anyway)
#   stamp    print the install stamp for the checkout as it is now
#
# The stamp (.forge-commit-installed) is the Forge commit, followed by
# "local <digest>" when the jars were built from a checkout with local changes.
set -euo pipefail

usage="usage: forge-jars.sh <project-dir> check|ensure|install|stamp"
project_dir="${1:?$usage}"
mode="${2:?$usage}"
cd "$project_dir"
scripts="$project_dir/gradle/scripts"
link="forge/.m2-local"
stamp_file=".forge-commit-installed"

# forge-m2.sh sets current_forge, forge_cache_mode and forge_m2.
case "$mode" in
  check | stamp) eval "$("$scripts/forge-m2.sh" "$project_dir" --resolve-only)" ;;
  ensure | install) eval "$("$scripts/forge-m2.sh" "$project_dir")" ;;
  *) echo "$usage" >&2; exit 2 ;;
esac
short="${current_forge:0:11}"

stamp() {
  if [ "$forge_cache_mode" = shared ]; then
    printf '%s\n' "$current_forge"
    return
  fi
  local untracked digest
  untracked="$(git -C forge ls-files --others --exclude-standard | grep -v '^\.m2-local' || true)"
  digest="$(
    {
      git -C forge diff HEAD --binary --no-color --no-ext-diff
      printf '%s\n' "$untracked"
      [ -z "$untracked" ] || printf '%s\n' "$untracked" | git -C forge hash-object --stdin-paths
    } | shasum | cut -d' ' -f1
  )"
  printf '%s local %s\n' "$current_forge" "$digest"
}

if [ "$mode" = stamp ]; then
  stamp
  exit 0
fi

stop() {
  echo "forge-jars: $1" >&2
  echo "  Run: $2" >&2
  exit 1
}

pin="$(git ls-files --stage forge | awk '{print $2}')"
[ -n "$pin" ] || stop "the forge submodule is not in the index" "git submodule update --init forge"
[ "$pin" = "$current_forge" ] ||
  stop "forge is checked out at $short, but the pin is ${pin:0:11}" \
    "git submodule update --init forge && just install-forge  (moved forge on purpose? git add forge)"

# Shared: a link to the commit's cache, which install-forge marks complete.
# Local: a real directory whose stamp matches the checkout and its changes.
stale=""
if [ "$forge_cache_mode" = shared ]; then
  linked=""
  [ ! -L "$link" ] || linked="$(basename "$(readlink "$link")")"
  if [ ! -e "$link" ] && [ -z "$linked" ]; then
    stale="no Forge jars are installed"
  elif [ -z "$linked" ]; then
    stale="the jars in $link were built from a checkout with local changes, and forge is now clean at $short"
  elif [ "$linked" != "$current_forge" ]; then
    stale="the Forge jars in $link were built from ${linked:0:11}, but forge is at $short"
  elif [ ! -f "$link/.install-complete" ]; then
    stale="no Forge jars are installed for $short"
  fi
else
  installed="$(cat "$stamp_file" 2>/dev/null || true)"
  if [ -L "$link" ] || [ ! -d "$link/forge" ] || [ -z "$installed" ]; then
    stale="forge has local changes and no jars are built from them"
  elif [ "$installed" != "$(stamp)" ]; then
    stale="forge has local changes the installed jars (${installed:0:11}) were not built from"
  fi
fi

if [ -z "$stale" ]; then
  if [ "$mode" != check ] && [ "$forge_cache_mode" = shared ] && [ "$(cat "$stamp_file" 2>/dev/null || true)" != "$current_forge" ]; then
    printf '%s\n' "$current_forge" > "$stamp_file"
  fi
  exit 0
fi
if [ "$mode" = install ]; then
  echo "forge-jars: $stale; installing"
  just --justfile "$project_dir/justfile" install-forge
  exit 0
fi
stop "$stale" "just install-forge"

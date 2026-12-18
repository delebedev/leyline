# Card & ability lookups against the local client SQLite DB.
# Imported by justfile — all variables available from parent.
# One validated database path comes from ClientCardDatabase via `card-db`;
# no recipe scans the installation directory or assigns LEYLINE_CARD_DB.

# Resolve one validated client card database path (LEYLINE_CARD_DB override or
# standard-location autodiscovery). Used by the operator recipes below.
_card_db_path := 'db="$(' + _cli + ' leyline.cli.CardDbPathKt)"'

# print the resolved, validated client card database path
[group('lookup')]
card-db:
    @{{_cli}} leyline.cli.CardDbPathKt

# bidirectional card lookup: grpIds → names, or name → grpIds (LIKE match)
[group('lookup')]
card query:
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"
    {{_card_db_path}}
    if [[ "{{query}}" =~ ^[0-9]+([[:space:]][0-9]+)*$ ]]; then
        ids=$(echo "{{query}}" | tr ' ' ',')
        sqlite3 "$db" "SELECT c.GrpId, l.Loc FROM Cards c JOIN Localizations_enUS l ON c.TitleId = l.LocId WHERE c.GrpId IN ($ids) ORDER BY c.GrpId;"
    else
        escaped=$(echo "{{query}}" | sed "s/'/''/g")
        sqlite3 "$db" "SELECT c.GrpId, l.Loc FROM Cards c JOIN Localizations_enUS l ON c.TitleId = l.LocId WHERE l.Formatted = 1 AND l.Loc LIKE '%$escaped%' ORDER BY c.GrpId;"
    fi

# validate all card names in a .pzl puzzle file against the client card DB
[group('lookup')]
puzzle-check file:
    #!/usr/bin/env bash
    set -euo pipefail
    cd "{{project_dir}}"
    {{_card_db_path}}
    if [ ! -f "{{file}}" ]; then echo "Puzzle file not found: {{file}}" >&2; exit 1; fi
    cards=$(grep -E '^(human|ai)(battlefield|hand|library|graveyard|exile|command|sideboard)=' "{{file}}" \
        | sed 's/^[^=]*=//' | tr ';' '\n' | sed 's/^ *//;s/ *$//' | grep -v '^$' \
        | sed 's/|.*//' \
        | grep -Ev '^(Plains|Island|Swamp|Mountain|Forest)$' | sort -u)
    fail=0
    while IFS= read -r name; do
        escaped=$(echo "$name" | sed "s/'/''/g")
        grp=$(sqlite3 "$db" "SELECT c.GrpId FROM Cards c JOIN Localizations_enUS l ON c.TitleId = l.LocId WHERE l.Formatted = 1 AND REPLACE(REPLACE(l.Loc, '<nobr>', ''), '</nobr>', '') = '$escaped' LIMIT 1;")
        if [ -z "$grp" ]; then echo "FAIL  $name"; fail=1; else echo "  OK  $name ($grp)"; fi
    done <<< "$cards"
    [ "$fail" -eq 0 ] && echo "All cards valid." || { echo "Missing cards — puzzle will crash."; exit 1; }

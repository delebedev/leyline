#!/usr/bin/env python3
"""Compare the game logs of two fixed-seed simclient runs.

Usage: python3 seed-diff.py <base-dir> <head-dir>

Each `<game>.log` holds one game's messages. A game differs when its log is not
byte-identical; for each such game this prints the first differing message as a
unified diff of its JSON. Exits 1 when any game differs or is missing.
"""

import difflib
import json
import sys
from pathlib import Path

CONTEXT = 3
MAX_LINES = 60
# Containers nested deeper than this print on one line: one annotation, object or action per line.
EXPANDED_DEPTH = 3


def lines(value, depth=0, prefix=""):
    """A message as text lines, one leaf container per line, so a diff names whole entries."""
    pad = "  " * depth
    if depth >= EXPANDED_DEPTH or not isinstance(value, (dict, list)) or not value:
        return [pad + prefix + json.dumps(value, separators=(",", ":"))]
    items = value.items() if isinstance(value, dict) else ((None, v) for v in value)
    out = [pad + prefix + ("{" if isinstance(value, dict) else "[")]
    for key, item in items:
        out += lines(item, depth + 1, "" if key is None else json.dumps(key) + ": ")
    out.append(pad + ("}" if isinstance(value, dict) else "]"))
    return out


def messages(path):
    """One JSON text per message, in log order."""
    out = []
    for line in path.read_text().splitlines():
        if not line.startswith("{"):
            continue
        event = json.loads(line)
        batch = event.get("greToClientEvent", {}).get("greToClientMessages")
        for message in batch if batch is not None else [event]:
            out.append("\n".join(lines(message)))
    return out


def games(directory):
    return {p.name: p for p in Path(directory).glob("*.log") if not p.name.endswith(".console.log")}


def describe(name, base, head):
    a, b = messages(base), messages(head)
    if a == b:
        # Same messages, grouped into log events differently: show the first differing log line.
        a, b = base.read_text().splitlines(), head.read_text().splitlines()
        first = next((i for i, (x, y) in enumerate(zip(a, b)) if x != y), min(len(a), len(b)))
        print(f"{name}: same messages, log differs at line {first + 1} ({len(a)} base, {len(b)} head lines)")
        x, y = (a[first] if first < len(a) else ""), (b[first] if first < len(b) else "")
        col = next((i for i, (p, q) in enumerate(zip(x, y)) if p != q), min(len(x), len(y)))
        start = max(0, col - 80)
        for side, line in (("base", x), ("head", y)):
            shown = line[start : col + 240] if line else "<end of log>"
            print(f"    {side} (from column {start + 1}): {shown}")
        return
    first = next((i for i, (x, y) in enumerate(zip(a, b)) if x != y), min(len(a), len(b)))
    print(f"{name}: differs at message {first} ({len(a)} base, {len(b)} head messages)")
    left = a[first].splitlines() if first < len(a) else ["<end of game>"]
    right = b[first].splitlines() if first < len(b) else ["<end of game>"]
    lines = list(difflib.unified_diff(left, right, "base", "head", lineterm="", n=CONTEXT))
    for line in lines[:MAX_LINES]:
        print("    " + line)
    if len(lines) > MAX_LINES:
        print(f"    ... {len(lines) - MAX_LINES} more diff lines")


def main():
    base, head = games(sys.argv[1]), games(sys.argv[2])
    differing = 0
    for name in sorted(base.keys() | head.keys()):
        if name not in base or name not in head:
            print(f"{name}: only in {'base' if name in base else 'head'}")
            differing += 1
        elif base[name].read_bytes() != head[name].read_bytes():
            describe(name, base[name], head[name])
            differing += 1
    print(f"{differing} of {len(base.keys() | head.keys())} games differ")
    return 1 if differing else 0


if __name__ == "__main__":
    sys.exit(main())

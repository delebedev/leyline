# Contributing to Leyline

**Know Magic well?** Tell us about a decision the game got wrong. Maybe
a spell resolves correctly, but you never get to choose which creature
to sacrifice. That missing choice is worth a report.

## Show us the position

Open a bug report under **Issues**. Tell us where you played, whose turn
it was, which cards were in play and what you did. Walk us through the
choices you expected and the first one that went wrong. Leave technical
details you don’t know to us.

**Enjoy puzzles?** A small position that reproduces a problem is a useful
contribution on its own. See how the [Lightning Bolt puzzle](data/puzzles/core-bolt-lethal.pzl)
sets up the board and the [lethal-spell scenario](data/puzzles/sets/core-turns.yaml)
plays it out. The [puzzle guide](docs/puzzle-harness.md) explains when
you need to play through the setup too.

## Send a change

AI agents write code, run tests and review changes here. The maintainer
sets priorities and decides what lands. You’re welcome to contribute
with or without AI.

Focused fixes, tests and new mechanics are welcome. Before starting a larger
change, check for an existing issue and tell us what you plan to tackle so
we can avoid duplicating work.

Forge decides which moves are legal. Leyline presents those choices and
carries the answers back. If you’re unsure where a fix belongs, bring the
position and we’ll help trace it.

Follow the [quickstart](README.md#-play-out-a-turn) to build Leyline and
play a scripted turn. Run the relevant test class, then the repository
checks before opening a pull request.

```bash
just test-one ShouldStopEvaluatorTest engine
just test-gate
```

In your pull request, describe what the player can do now. Point to the
test or puzzle that shows it, and tell us what you haven’t checked.

## What you can share

Use fixtures you wrote or generated with Leyline. Interoperability
identifiers such as grpIds, set codes and type numbers are fine.
Keep proprietary data, external service responses and player data out
of issues and patches. Share log excerpts only from your own local
Leyline session (`just serve`) and remove personal details first.

[Report security issues privately](SECURITY.md).

## License

GPL-3.0, inherited from [Forge](https://github.com/Card-Forge/forge).

# Leyline

An embeddable Kotlin runtime for local playtesting, powered by
[Forge](https://github.com/Card-Forge/forge).

Start a match from a puzzle, script a turn, or connect your own frontend.
Forge decides what each player can do and resolves their choices. Leyline
turns those decisions into prompts and sends each player their view of the game.

```mermaid
flowchart LR
    host([Embedded application]) <--> runtime
    test([Scripted scenario]) <--> runtime
    client([Native client]) <--> adapter[Local server] <--> runtime
    runtime("Leyline<br/>Match runtime") <--> rules("Forge<br/>Game rules")

    classDef entry fill:#eef2ff,stroke:#818cf8,color:#312e81
    classDef bridge fill:#f1f5f9,stroke:#94a3b8,color:#334155
    classDef core fill:#4338ca,stroke:#a5b4fc,stroke-width:2px,color:#ffffff
    classDef engine fill:#115e59,stroke:#5eead4,stroke-width:2px,color:#ffffff
    class host,test,client entry
    class adapter bridge
    class runtime core
    class rules engine
```

## ⚡ Play out a turn

Your opponent has **3 life**. You have an untapped Mountain and Lightning
Bolt in hand. Run the turn locally with no client or server setup.

On macOS or Linux, install Git, JDK 21, Maven, Python 3 and
[just](https://github.com/casey/just). Bootstrap checks out the submodules,
builds Forge and Leyline, and sets up Git hooks.

```bash
git clone --recursive https://github.com/delebedev/leyline.git
cd leyline
just bootstrap
./gradlew :engine:testAcceptance -PacceptanceSuites=core-turns -PacceptanceScenarios=lethal-spell
```

The [script](data/puzzles/sets/core-turns.yaml) casts Lightning Bolt, targets
the opponent and passes priority until the match ends. A successful run
prints `BUILD SUCCESSFUL` after checking the winner and loser.

Compare the [starting position](data/puzzles/core-bolt-lethal.pzl) with
the three steps in `lethal-spell`. The [puzzle guide](docs/puzzle-harness.md)
explains how to set up your own position.

## 🧭 Explore Leyline

- [Architecture](docs/architecture.md) - follow a player decision through the runtime and back.
- [Developer guides](docs/index.md) - explore testing, optional client setup and diagnostics.
- [Contributing](CONTRIBUTING.md) - run focused tests and the repository checks.

## Scope

Leyline supports local playtesting and protocol experimentation. It does
not host public games or distribute card art, sounds, or other game assets.

## License

GPL-3.0, inherited from Forge. See [LICENSE](LICENSE), [LEGAL](LEGAL.md), and
[NOTICE](NOTICE). See [Security](SECURITY.md) to report a vulnerability.

---

This project is not affiliated with, endorsed by, or connected to Wizards of
the Coast, Hasbro, or any of their affiliates. "Magic: The Gathering" is a
trademark of Wizards of the Coast LLC.

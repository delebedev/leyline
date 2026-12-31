# Contributing

## Ways to help

**Play and report bugs.** Most valuable. Play a game, hit something weird,
[open an issue](https://github.com/delebedev/leyline/issues).

**Fix an issue.** Browse [open issues](https://github.com/delebedev/leyline/issues),
pick one. Bug fixes with a test get merged fastest.

**Add a mechanic.** Bug fixes, focused mechanic support, and tests all help.

Focused fixes that fit Leyline's scope and content rules are especially welcome.

## Setup

Follow the [README quickstart](README.md#-play-out-a-turn) to build Leyline
and run a scripted turn.

## Testing

Run one engine test class by name, then run the repository checks before
opening a pull request.

```bash
just test-one ShouldStopEvaluatorTest engine
just test-gate
```

## Content rules

This project reimplements a protocol for interoperability. Keep it clean:

- **No third-party proprietary data.** No external service responses, vendor databases, or user data. Test fixtures must be synthetic or project-generated.
- **Client log snippets in bug reports** should come from local leyline sessions (`just serve`).
- **Interop identifiers are fine.** grpIds, set codes, type numbers, loc keys.
- **Tone:** "protocol implementation" or "local client-compatible server", not "private server".

## AI contributors

Built with AI agents. [AGENTS.md](AGENTS.md) is the deep guide; `CLAUDE.md` is a compatibility link.

## License

GPL-3.0, inherited from [Forge](https://github.com/Card-Forge/forge).

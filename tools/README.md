# Code checks written for this project

`detekt-rules` adds Leyline's own rules to [detekt](https://detekt.dev), the tool that checks the Kotlin code.

These are not the commands you run: list those with `just`, and find them in the [justfile](../justfile) and [just](../just). Scripts the build uses are in [gradle/scripts](../gradle/scripts).

**Start here:** [LeylineRuleSetProvider.kt](detekt-rules/src/main/kotlin/leyline/detekt/LeylineRuleSetProvider.kt) lists every rule, and each rule is a file beside it. The `leyline` section of [detekt.yml](../gradle/detekt.yml) switches them on.

- Most rules guard the tests, for example against fixed waits and checks that can never fail.
- `NoGameInMappers` guards the engine: code that builds messages must not read the running game.

---
name: Bug
about: Something a player sees go wrong
labels: bug
---

<!-- Title: what the player sees, not the cause. -->

**Symptom:** <!-- one sentence, from the player's view -->

**Repro** · <!-- head --> · Web `<sha>` · core `<sha>` · Forge `<sha>`
1. Board: <!-- puzzle handle or one-line board -->
2. <!-- action -->
- Expected:
- Actual:
- Control: <!-- the same board without the trigger behaves normally -->

<!-- More cases: repeat the Repro block as **Repro B — <name>**. -->

**Owner:** <!-- seam or module --> · **Impact:** <!-- blocks play | wrong game state | cosmetic -->

**Done when**
- [ ] <!-- the rule, for every case this fix covers, not only the reported card -->
- [ ] <!-- what must keep working: the nearby cases that are right today -->

<details><summary>Mechanism</summary>

<!-- Suspected path with file or symbol. Say whether it is confirmed or a hypothesis. -->

</details>

<details><summary>Evidence and limits</summary>

- Reproduced: <!-- where and how -->
- Not verified: <!-- platforms, the original report's match, any deployed fix -->
- Related: <!-- issues or pull requests -->

</details>

package leyline.behavior.cards

import forge.game.ability.effects.PlayEffect
import forge.game.trigger.TriggerType
import forge.game.zone.ZoneType
import io.kotest.matchers.shouldBe
import leyline.testkit.BoardTest

class SuspendedDamageTargetTest :
    BoardTest({
        test("suspended Furious Reprisal chooses two distinct targets") {
            val board =
                startPuzzleAtMain1(
                    """
                    [metadata]
                    Name:Suspended Furious Reprisal
                    Goal:Win
                    Turns:4
                    Difficulty:Easy
                    Description:The AI has two legal targets for Furious Reprisal.
                    [state]
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Leyline of Sanctity
                    humanlibrary=Island
                    aibattlefield=Darksteel Myr
                    aiexile=Furious Reprisal
                    ailibrary=Mountain
                    """.trimIndent(),
                )
            val ai = board.ai
            val myr = ai.battlefield.card("Darksteel Myr")
            val source = ai.exile.card("Furious Reprisal")
            source.addChangedCardKeywords(listOf("Suspend"), emptyList(), false, board.game.nextTimestamp, null)
            source.setLastKnownZone(ai.getZone(ZoneType.Exile))
            val freeCast = source.triggers.single { it.mode == TriggerType.CounterRemoved }.ensureAbility()
            freeCast.activatingPlayer = ai

            PlayEffect().resolve(freeCast)

            val cast = board.game.stack.peekAbility()
            cast.hostCard.name shouldBe "Furious Reprisal"
            cast.targets.toSet() shouldBe setOf(myr, ai)
        }
    })

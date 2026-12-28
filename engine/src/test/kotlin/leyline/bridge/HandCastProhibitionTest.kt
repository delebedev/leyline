package leyline.bridge

import forge.game.ability.AbilityUtils
import forge.game.phase.PhaseType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.BoardTest
import leyline.testkit.ofType
import wotc.mtgo.gre.external.messaging.Messages.ActionType

class HandCastProhibitionTest :
    BoardTest({
        test("a funded cast never names Silence's off-battlefield effect") {
            val board =
                startWithBoard { _, human, ai ->
                    addCard("Fog", human, ZoneType.Hand)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Silence", ai, ZoneType.Graveyard)
                }
            val iid = board.human.hand.iid("Fog")
            board
                .actions()
                .ofType(ActionType.Cast)
                .single()
                .instanceId shouldBe iid

            val silence =
                board.ai.graveyard
                    .card("Silence")
                    .firstSpellAbility
                    .also { it.activatingPlayer = board.ai }
            AbilityUtils.resolve(silence)
            val fog =
                board.human.hand
                    .card("Fog")
                    .firstSpellAbility
            val actions = board.actions()
            assertSoftly {
                fog.canPlay() shouldBe true
                passesCastStartChecks(fog) shouldBe false
                actions.actionsList.none { it.instanceId == iid } shouldBe true
                actions.inactiveActionsList.none { it.instanceId == iid || it.disqualifyingSourceId != 0 } shouldBe true
            }
        }

        for (restricted in listOf(false, true)) {
            test("an untimely creature cast does not gain a reason even with Codie present: $restricted") {
                val board =
                    startWithBoard { _, human, _ ->
                        addCard("Elvish Mystic", human, ZoneType.Hand)
                        addCard("Forest", human, ZoneType.Battlefield)
                        if (restricted) addCard("Codie, Vociferous Codex", human, ZoneType.Battlefield)
                    }
                val mystic = board.human.hand.iid("Elvish Mystic")
                val main = board.actions()
                if (restricted) {
                    main.inactiveActionsList.singleOrNull { it.instanceId == mystic }?.disqualifyingSourceId shouldBe
                        board.human.battlefield.iid("Codie, Vociferous Codex")
                } else {
                    main.ofType(ActionType.Cast).single().instanceId shouldBe mystic
                }

                board.game.phaseHandler.devModeSet(PhaseType.UPKEEP, board.human)
                val upkeep = board.actions()
                assertSoftly {
                    upkeep.actionsList.none { it.instanceId == mystic } shouldBe true
                    upkeep.inactiveActionsList.none { it.instanceId == mystic } shouldBe true
                }
            }
        }
    })

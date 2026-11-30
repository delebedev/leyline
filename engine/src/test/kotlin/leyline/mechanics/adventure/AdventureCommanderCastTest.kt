package leyline.mechanics.adventure

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.shouldHaveNoLostPlays
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

private const val BOFUR = "Bofur, Reliable Guardian"

private fun commanderPuzzle(commanderCasts: Int = 0): String =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=40
    AILife=40

    humancommand=$BOFUR|IsCommander${if (commanderCasts > 0) "|CommanderCast:$commanderCasts" else ""}
    humanbattlefield=Grizzly Bears;Plains;Plains;Plains;Plains;Plains;Plains
    humanlibrary=Plains;Plains;Plains
    ailibrary=Island;Island;Island
    """.trimIndent()

/** An Adventure commander offers each castable face from the command zone. */
class AdventureCommanderCastTest :
    SessionTest({
        fun MatchFlowHarness.commandOffers(): List<Action> {
            val iid = instanceIdOf(BOFUR, zone = ZoneType.Command)
            return allMessages
                .last { it.hasActionsAvailableReq() }
                .actionsAvailableReq.actionsList
                .filter { it.instanceId == iid }
        }

        fun Action.cost(color: ManaColor): Int = manaCostList.filter { it.colorList.contains(color) }.sumOf { it.count }

        session(
            "an Adventure commander offers its creature as Cast and its Adventure as CastAdventure",
            puzzle = commanderPuzzle(),
            offerDiff = true,
        ) {
            bridge.offerDiffDiagnostics.snapshot().shouldHaveNoLostPlays()
            val offers = commandOffers()
            val creature = offers.single { it.actionType == ActionType.Cast }
            val adventure = offers.single { it.actionType == ActionType.CastAdventure }
            // protocol: CastAdventure.parent-instance, CastAdventure.face-cost
            assertSoftly {
                creature.cost(ManaColor.Generic) shouldBe 0
                creature.cost(ManaColor.White_afc9) shouldBe 1
                adventure.cost(ManaColor.Generic) shouldBe 1
                adventure.cost(ManaColor.White_afc9) shouldBe 1
                adventure.alternativeGrpId shouldBe 0
                adventure.abilityGrpId shouldBe 0
            }
        }

        session(
            "commander tax adds two generic mana to both faces of an Adventure commander",
            puzzle = commanderPuzzle(commanderCasts = 1),
        ) {
            val offers = commandOffers()
            assertSoftly {
                offers.single { it.actionType == ActionType.Cast }.cost(ManaColor.Generic) shouldBe 2
                offers.single { it.actionType == ActionType.CastAdventure }.cost(ManaColor.Generic) shouldBe 3
            }
        }

        session(
            "an Adventure cast from the command zone counts as a commander cast and the creature is castable from exile",
            puzzle = commanderPuzzle(),
        ) {
            val commander = human.commanders.single()
            holdNextOptionalAction()
            val beforeCast = messageSnapshot()
            submitAction(commandOffers().single { it.actionType == ActionType.CastAdventure })
            selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
            passUntilResolved(maxPasses = 20)
            human.getCommanderCast(commander) shouldBe 1
            val returnPrompt = messagesSince(beforeCast).lastOrNull { it.type == GREMessageType.OptionalActionMessage_695e }
            returnPrompt.shouldNotBeNull()
            returnPrompt.prompt.promptId shouldBe PromptIds.COMMANDER_RETURN_TO_COMMAND
            respondToOptionalAction(accept = false)

            human.exile.card(BOFUR).isOnAdventure shouldBe true
            castSpellByName(BOFUR, ZoneType.Exile).shouldBeTrue()
            passUntilResolved(maxPasses = 20)
            assertSoftly {
                human.battlefield.card(BOFUR).name shouldBe BOFUR
                human.getCommanderCast(commander) shouldBe 1
            }
        }
    })

package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.bridge.types.StaticChoiceIds
import leyline.game.codes.DetailKeys
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.tooling.headless.MatchFlowHarness
import leyline.tooling.headless.ScriptedAction
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.StaticList

/**
 * A type or color the opponent chooses as it plays a land reaches the player as a static-list
 * `ChoiceResult` row naming the land and the opponent's seat, as for the player's own choices.
 */
class AnnouncedChoiceTest :
    SessionTest({
        fun puzzle(land: String) =
            """
            ActivePlayer=AI
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Mountain
            humanlibrary=Mountain;Mountain;Mountain
            aihand=$land
            aibattlefield=Grizzly Bears
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        fun MatchFlowHarness.choiceRows(): List<AnnotationInfo> {
            passUntil { ai.getZone(ZoneType.Hand).isEmpty && game().stack.isEmpty && !game().stack.hasSimultaneousStackEntries() }
            return allMessages
                .filter { it.hasGameStateMessage() }
                .flatMap { it.gameStateMessage.annotationsList }
                .filter { AnnotationType.ChoiceResult in it.typeList }
        }

        fun MatchFlowHarness.landIid(name: String) = instanceIdOf(name, ai)

        fun AnnotationInfo.shouldNameAiChoice(
            land: Int,
            domain: StaticList,
            value: Int?,
        ) = assertSoftly {
            affectorId shouldBe land
            affectedIdsList shouldBe listOf(2)
            detailInt(DetailKeys.CHOICE_DOMAIN) shouldBe domain.number
            detailInt(DetailKeys.CHOICE_VALUE) shouldBe value
            detailInt(DetailKeys.CHOICE_SENTIMENT) shouldBe 2
        }

        session(
            "the opponent's Cavern of Souls creature type",
            turns = 3,
            puzzle = puzzle("Cavern of Souls"),
            aiScript = listOf(ScriptedAction.PlayLand("Cavern of Souls")),
        ) {
            val rows = choiceRows()
            val cavern = ai.getZone(ZoneType.Battlefield).cards.single { it.name == "Cavern of Souls" }
            rows shouldHaveSize 1
            rows.single().shouldNameAiChoice(
                landIid("Cavern of Souls"),
                StaticList.SubTypes,
                StaticChoiceIds.subtypeIdFor(cavern.chosenType),
            )
        }

        session(
            "the opponent's Uncharted Haven color",
            turns = 3,
            puzzle = puzzle("Uncharted Haven"),
            aiScript = listOf(ScriptedAction.PlayLand("Uncharted Haven")),
        ) {
            val rows = choiceRows()
            val haven = ai.getZone(ZoneType.Battlefield).cards.single { it.name == "Uncharted Haven" }
            rows shouldHaveSize 1
            rows.single().shouldNameAiChoice(
                landIid("Uncharted Haven"),
                StaticList.Colors,
                StaticChoiceIds.colorIdForName(haven.chosenColor),
            )
        }

        session(
            "the opponent's Sejiri Steppe protection color",
            turns = 3,
            puzzle = puzzle("Sejiri Steppe"),
            aiScript = listOf(ScriptedAction.PlayLand("Sejiri Steppe")),
        ) {
            val rows = choiceRows()
            rows shouldHaveSize 1
            // The protection ends with the turn, so the value is checked against the five colors.
            val color = rows.single().detailInt(DetailKeys.CHOICE_VALUE)
            (color in 1..5) shouldBe true
            rows.single().shouldNameAiChoice(landIid("Sejiri Steppe"), StaticList.CardColors, color)
        }
    })

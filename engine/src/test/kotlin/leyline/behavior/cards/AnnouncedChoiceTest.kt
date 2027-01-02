package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import leyline.bridge.types.StaticChoiceIds
import leyline.game.codes.DetailKeys
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.gameStateMessages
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
        fun puzzle(
            land: String,
            aiHand: String = "",
            aiBattlefield: String = "Grizzly Bears",
        ) = """
            ActivePlayer=AI
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Mountain
            humanlibrary=Mountain;Mountain;Mountain
            aihand=$land$aiHand
            aibattlefield=$aiBattlefield
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        fun humanPuzzle(land: String) =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$land
            humanlibrary=Mountain;Mountain;Mountain
            aibattlefield=Grizzly Bears
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        fun MatchFlowHarness.allChoiceRows(): List<AnnotationInfo> =
            allMessages
                .filter { it.hasGameStateMessage() }
                .flatMap { it.gameStateMessage.annotationsList }
                .filter { AnnotationType.ChoiceResult in it.typeList }

        fun MatchFlowHarness.choiceRows(card: String): List<AnnotationInfo> {
            passUntil {
                ai.getZone(ZoneType.Battlefield).cards.any { it.name == card } &&
                    game().stack.isEmpty &&
                    !game().stack.hasSimultaneousStackEntries()
            }
            return allChoiceRows()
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
            val rows = choiceRows("Cavern of Souls")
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
            val rows = choiceRows("Uncharted Haven")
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
            val rows = choiceRows("Sejiri Steppe")
            rows shouldHaveSize 1
            // The protection ends with the turn, so the value is checked against the five colors.
            val color = rows.single().detailInt(DetailKeys.CHOICE_VALUE)
            (color in 1..5) shouldBe true
            rows.single().shouldNameAiChoice(landIid("Sejiri Steppe"), StaticList.CardColors, color)
        }

        session(
            "the opponent's Thriving Isle color, chosen from four, names CardColors",
            turns = 3,
            puzzle = puzzle("Thriving Isle"),
            aiScript = listOf(ScriptedAction.PlayLand("Thriving Isle")),
        ) {
            val rows = choiceRows("Thriving Isle")
            val isle = ai.getZone(ZoneType.Battlefield).cards.single { it.name == "Thriving Isle" }
            rows shouldHaveSize 1
            rows.single().shouldNameAiChoice(
                landIid("Thriving Isle"),
                StaticList.CardColors,
                StaticChoiceIds.colorIdForName(isle.chosenColor),
            )
        }

        session(
            "the opponent's Desert Cenote colors, from a hand of all five colors, name Colors",
            turns = 3,
            puzzle = puzzle("Desert Cenote", aiHand = ";Savannah Lions;Counterspell;Duress;Shock;Llanowar Elves"),
            aiScript = listOf(ScriptedAction.PlayLand("Desert Cenote")),
        ) {
            val rows = choiceRows("Desert Cenote")
            val cenote = ai.getZone(ZoneType.Battlefield).cards.single { it.name == "Desert Cenote" }
            cenote.chosenColors.toList().shouldNotBeEmpty()
            rows.map { it.detailInt(DetailKeys.CHOICE_VALUE) } shouldBe cenote.chosenColors.map { StaticChoiceIds.colorIdForName(it) }
            rows.forEach { it.shouldNameAiChoice(landIid("Desert Cenote"), StaticList.Colors, it.detailInt(DetailKeys.CHOICE_VALUE)) }
        }

        session(
            "the opponent's Cloud Key card type has a CardTypes result and a remembered link",
            turns = 3,
            puzzle = puzzle("Cloud Key", aiBattlefield = "Forest;Forest;Forest"),
            aiScript = listOf(ScriptedAction.CastSpell("Cloud Key")),
        ) {
            val rows = choiceRows("Cloud Key")
            val key = ai.getZone(ZoneType.Battlefield).cards.single { it.name == "Cloud Key" }
            rows shouldHaveSize 1
            rows.single().shouldNameAiChoice(
                instanceIdOf("Cloud Key", ai),
                StaticList.CardTypes,
                StaticChoiceIds.cardTypeIdFor(key.chosenType),
            )
            val birth = allMessages.gameStateMessages().single { rows.single() in it.annotationsList }
            val link =
                birth.persistentAnnotationsList.single {
                    AnnotationType.LinkInfo in it.typeList && it.affectorId == rows.single().affectorId
                }
            link.affectedIdsList shouldBe listOf(5, checkNotNull(StaticChoiceIds.cardTypeIdFor(key.chosenType)))
        }

        session("the player's own Uncharted Haven color has one row, from its prompt", puzzle = humanPuzzle("Uncharted Haven")) {
            playLand("Uncharted Haven").shouldBe(true)
            passUntil(8) { allMessages.any { it.hasSelectNReq() } }.shouldBe(true)
            respondToSelectN(listOf(4))
            passUntilResolved()
            val rows = allChoiceRows()
            rows shouldHaveSize 1
            assertSoftly {
                rows.single().affectedIdsList shouldBe listOf(1)
                rows.single().detailInt(DetailKeys.CHOICE_DOMAIN) shouldBe StaticList.Colors.number
                rows.single().detailInt(DetailKeys.CHOICE_VALUE) shouldBe 4
            }
        }

        session("the player's own random Gem Bazaar color has one row, recorded by the player", puzzle = humanPuzzle("Gem Bazaar")) {
            playLand("Gem Bazaar").shouldBe(true)
            passUntilResolved()
            val bazaar = human.getZone(ZoneType.Battlefield).cards.single { it.name == "Gem Bazaar" }
            val rows = allChoiceRows()
            rows shouldHaveSize 1
            assertSoftly {
                rows.single().affectorId shouldBe instanceIdOf("Gem Bazaar", human)
                rows.single().affectedIdsList shouldBe listOf(1)
                rows.single().detailInt(DetailKeys.CHOICE_DOMAIN) shouldBe StaticList.Colors.number
                rows.single().detailInt(DetailKeys.CHOICE_VALUE) shouldBe StaticChoiceIds.colorIdForName(bazaar.chosenColor)
            }
        }
    })

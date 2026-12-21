package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.bridge.types.StaticChoiceIds
import leyline.game.codes.DetailKeys
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.detailString
import leyline.tooling.headless.MatchFlowHarness
import leyline.tooling.headless.ScriptedAction
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/**
 * On the Forge catalog, a permanent's remembered type or color is linked to the ability that
 * chose it, the "As this enters, choose ..." row, even when the card has no static ability.
 */
class LinkInfoChoiceSourceTest :
    SessionTest({
        fun puzzle(card: String) =
            """
            ActivePlayer=AI
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Mountain
            humanlibrary=Mountain;Mountain;Mountain
            aihand=$card
            aibattlefield=Mountain;Mountain;Mountain;Grizzly Bears
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        fun MatchFlowHarness.linkInfoFor(card: String): AnnotationInfo {
            passUntil {
                ai.getZone(ZoneType.Battlefield).cards.any { it.name == card } &&
                    game().stack.isEmpty &&
                    !game().stack.hasSimultaneousStackEntries()
            }
            val iid = instanceIdOf(card, ai)
            return allMessages
                .filter { it.hasGameStateMessage() }
                .flatMap { it.gameStateMessage.persistentAnnotationsList }
                .last { AnnotationType.LinkInfo in it.typeList && it.affectorId == iid }
        }

        /** The card's "As this enters, choose ..." row: its enters-replacement keyword. */
        fun MatchFlowHarness.choosingAbility(card: String): Int {
            val repository = bridge.cardRepository
            val data = checkNotNull(repository.findByGrpId(checkNotNull(repository.findGrpIdByName(card))))
            return data.abilityIds
                .map { it.first }
                .single { repository.findAbilityLocalization(it)?.declaration?.startsWith("ETBReplacement:") == true }
        }

        session(
            "Cavern of Souls, with no static ability, links its creature type to its choosing ability",
            turns = 3,
            puzzle = puzzle("Cavern of Souls"),
            aiScript = listOf(ScriptedAction.PlayLand("Cavern of Souls")),
        ) {
            val linkInfo = linkInfoFor("Cavern of Souls")
            val cavern = ai.getZone(ZoneType.Battlefield).cards.single { it.name == "Cavern of Souls" }
            assertSoftly {
                // protocol: LinkInfo.type-shape
                linkInfo.affectedIdsList shouldBe listOf(6, StaticChoiceIds.subtypeIdFor(cavern.chosenType))
                // protocol: LinkInfo.choice-kind
                linkInfo.detailString(DetailKeys.CHOOSE_LINK_TYPE) shouldBe "Type"
                linkInfo.detailInt(DetailKeys.SOURCE_ABILITY_GRPID) shouldBe choosingAbility("Cavern of Souls")
            }
        }

        session(
            "Uncharted Haven links its color to its choosing ability, not its enters-tapped replacement",
            turns = 3,
            puzzle = puzzle("Uncharted Haven"),
            aiScript = listOf(ScriptedAction.PlayLand("Uncharted Haven")),
        ) {
            val linkInfo = linkInfoFor("Uncharted Haven")
            assertSoftly {
                linkInfo.detailString(DetailKeys.CHOOSE_LINK_TYPE) shouldBe "Color"
                linkInfo.detailInt(DetailKeys.SOURCE_ABILITY_GRPID) shouldBe choosingAbility("Uncharted Haven")
            }
        }

        session(
            "Heraldic Banner links its color to its choosing ability, not its anthem",
            turns = 3,
            puzzle = puzzle("Heraldic Banner"),
            aiScript = listOf(ScriptedAction.CastSpell("Heraldic Banner")),
        ) {
            val linkInfo = linkInfoFor("Heraldic Banner")
            assertSoftly {
                linkInfo.detailString(DetailKeys.CHOOSE_LINK_TYPE) shouldBe "Color"
                linkInfo.detailInt(DetailKeys.SOURCE_ABILITY_GRPID) shouldBe choosingAbility("Heraldic Banner")
            }
        }
    })

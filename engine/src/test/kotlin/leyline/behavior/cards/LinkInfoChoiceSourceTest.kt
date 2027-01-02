package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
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
 * A choice an activated ability makes is not remembered, and gets no row.
 */
class LinkInfoChoiceSourceTest :
    SessionTest({
        fun puzzle(
            card: String,
            aiLands: String = "Mountain;Mountain;Mountain",
        ) = """
            ActivePlayer=AI
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Mountain
            humanlibrary=Mountain;Mountain;Mountain
            aihand=$card
            aibattlefield=$aiLands;Grizzly Bears
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        fun MatchFlowHarness.linkInfoRows(iid: Int): List<AnnotationInfo> =
            allMessages
                .filter { it.hasGameStateMessage() }
                .flatMap { it.gameStateMessage.persistentAnnotationsList }
                .filter { AnnotationType.LinkInfo in it.typeList && it.affectorId == iid }

        fun MatchFlowHarness.linkInfoFor(
            card: String,
            controller: forge.game.player.Player = ai,
        ): AnnotationInfo {
            passUntil {
                controller.getZone(ZoneType.Battlefield).cards.any { it.name == card } &&
                    game().stack.isEmpty &&
                    !game().stack.hasSimultaneousStackEntries()
            }
            return linkInfoRows(instanceIdOf(card, controller)).last()
        }

        /** The card's one "As this enters, choose ..." row: its enters-replacement keyword or replacement. */
        fun MatchFlowHarness.choosingAbility(card: String): Int {
            val repository = bridge.cardRepository
            val data = checkNotNull(repository.findByGrpId(checkNotNull(repository.findGrpIdByName(card))))
            return data.abilityIds
                .map { it.first }
                .single { id ->
                    val localization = repository.findAbilityLocalization(id)
                    localization?.declaration?.startsWith("ETBReplacement:") == true ||
                        localization?.text?.contains("enters, choose") == true
                }
        }

        session(
            "A public card name belongs to the permanent that remembers it",
            turns = 3,
            puzzle =
                puzzle(
                    "",
                    "Pithing Needle|NamedCard:Prodigal Pyromancer",
                ).replace(
                    "ActivePlayer=AI",
                    "ActivePlayer=Human",
                ).replace("humanbattlefield=Mountain", "humanbattlefield=Prodigal Pyromancer;Mountain"),
        ) {
            val needle = ai.getZone(ZoneType.Battlefield).cards.single { it.name == "Pithing Needle" }
            val repository = bridge.cardRepository
            needle.namedCards.distinct() shouldBe listOf("Prodigal Pyromancer")
            val source = checkNotNull(repository.findByGrpId(checkNotNull(repository.findGrpIdByName(needle.name))))
            repository.findChoiceAbilityGrpId(source) shouldBe choosingAbility(needle.name)
            val row = linkInfoFor(needle.name)
            row.detailString(DetailKeys.CHOOSE_LINK_TYPE) shouldBe "CardName"
            row.affectedIdsList shouldBe listOf(repository.findGrpIdByName("Prodigal Pyromancer"))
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
                // protocol: LinkInfo.subtype-shape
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

        session(
            "Callous Oppressor links the type chosen in its enters effect's sub-ability",
            turns = 3,
            puzzle = puzzle("Callous Oppressor", aiLands = "Island;Island;Island"),
            // Arena's subtype enum lacks some of Forge's creature types.
            allowPromptOptionGaps = true,
            aiScript = listOf(ScriptedAction.CastSpell("Callous Oppressor")),
        ) {
            val linkInfo = linkInfoFor("Callous Oppressor")
            assertSoftly {
                linkInfo.detailString(DetailKeys.CHOOSE_LINK_TYPE) shouldBe "Type"
                linkInfo.detailInt(DetailKeys.SOURCE_ABILITY_GRPID) shouldBe choosingAbility("Callous Oppressor")
            }
        }

        session(
            "Banner of Kinship links its type to its enters replacement, not its anthem",
            turns = 3,
            puzzle = puzzle("Banner of Kinship", aiLands = "Mountain;Mountain;Mountain;Mountain;Mountain"),
            aiScript = listOf(ScriptedAction.CastSpell("Banner of Kinship")),
        ) {
            val linkInfo = linkInfoFor("Banner of Kinship")
            assertSoftly {
                linkInfo.detailString(DetailKeys.CHOOSE_LINK_TYPE) shouldBe "Type"
                linkInfo.detailInt(DetailKeys.SOURCE_ABILITY_GRPID) shouldBe choosingAbility("Banner of Kinship")
            }
        }

        session(
            "Caldera Kavu's color, chosen by an activated ability, is not a remembered choice",
            turns = 3,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Caldera Kavu;Forest
                humanlibrary=Mountain;Mountain;Mountain
                aibattlefield=Grizzly Bears
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            activateAbility("Caldera Kavu", abilityIndex = 1) shouldBe true
            passUntil { allMessages.any { it.hasSelectNReq() } } shouldBe true
            respondToSelectN(listOf(StaticChoiceIds.colorIdForName("Blue")!!))
            passUntilResolved()
            val kavu = human.getZone(ZoneType.Battlefield).cards.single { it.name == "Caldera Kavu" }
            assertSoftly {
                kavu.chosenColor shouldBe "blue"
                linkInfoRows(instanceIdOf("Caldera Kavu", human)).shouldBeEmpty()
            }
        }

        session(
            "Hall of Gemstone's color, chosen by its upkeep trigger, is not a remembered choice",
            turns = 3,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Forest
                humanlibrary=Mountain;Mountain;Mountain
                aihand=Llanowar Elves;Giant Growth
                aibattlefield=Hall of Gemstone;Grizzly Bears
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val hall = ai.getZone(ZoneType.Battlefield).cards.single { it.name == "Hall of Gemstone" }
            passUntil { hall.hasChosenColor() } shouldBe true
            linkInfoRows(instanceIdOf("Hall of Gemstone", ai)).shouldBeEmpty()
        }
    })

package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.bridge.handoff.PromptOptionGap
import leyline.bridge.types.StaticChoiceIds
import leyline.config.CostChoicePresentation
import leyline.game.codes.DetailKeys
import leyline.testkit.*
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.detailString
import leyline.testkit.lastGsmMatching
import leyline.testkit.promptOptionGaps
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.IdType
import wotc.mtgo.gre.external.messaging.Messages.SelectionListType
import wotc.mtgo.gre.external.messaging.Messages.StaticList

@FixturePinned
class BannerStaticChoiceTest :
    SessionTest({
        session(
            "Patchwork Banner exposes the full creature subtype static subset",
            puzzleFile = "data/puzzles/patchwork-banner-static-choice.pzl",
            allowPromptOptionGaps = true,
        ) {
            val req = castSpellUntilSelectNReq("Patchwork Banner")
            val ids = req.idsList

            assertSoftly {
                // Arena's subtype enum has no value for some of Forge's creature types; they are counted, not shown.
                bridge.promptOptionGaps().map { it.gap }.toSet() shouldBe setOf(PromptOptionGap.UnmappedValue)
                req.listType shouldBe SelectionListType.StaticSubset
                req.staticList shouldBe StaticList.SubTypes
                req.idsCount shouldBeGreaterThan 200
                ids shouldContain StaticChoiceIds.subtypeIdFor("Goblin")!!
                ids shouldContain StaticChoiceIds.subtypeIdFor("Berserker")!!
                ids shouldContain StaticChoiceIds.subtypeIdFor("Human")!!
                ids shouldContain StaticChoiceIds.subtypeIdFor("Kithkin")!!
                ids shouldContain StaticChoiceIds.subtypeIdFor("Borg")!!
            }
        }

        session(
            "Patchwork Banner offers creature types without an enum value as named labels under Forge-text labels",
            puzzleFile = "data/puzzles/patchwork-banner-static-choice.pzl",
            costChoicePresentation = CostChoicePresentation.ForgeText,
        ) {
            val req = castSpellUntilSelectNReq("Patchwork Banner")
            val labels = req.prompt.parametersList.map { it.stringValue }
            val dalek = labels.indexOf("Dalek") + 1

            assertSoftly {
                req.listType shouldBe SelectionListType.Dynamic
                req.idType shouldBe IdType.PromptParameterIndex
                req.staticList shouldBe StaticList.None_a56d
                labels shouldContain "Goblin"
                labels shouldContain "Dalek"
                req.idsList shouldBe labels.indices.map { it + 1 }
            }
            respondToSelectN(listOf(dalek))
            passUntilResolved()
            assertSoftly {
                human.battlefield.card("Patchwork Banner").chosenType shouldBe "Dalek"
                allMessages.lastGsmMatching { gsm -> gsm.annotationsList.any { AnnotationType.ChoiceResult in it.typeList } } shouldBe null
            }
        }

        session(
            "Patchwork Banner records an enum-valued pick from Forge-text labels as a static subtype choice",
            puzzleFile = "data/puzzles/patchwork-banner-static-choice.pzl",
            costChoicePresentation = CostChoicePresentation.ForgeText,
        ) {
            val req = castSpellUntilSelectNReq("Patchwork Banner")
            val goblinId = StaticChoiceIds.subtypeIdFor("Goblin")!!
            respondToSelectN(listOf(req.prompt.parametersList.indexOfFirst { it.stringValue == "Goblin" } + 1))
            passUntilResolved()

            val choiceResult =
                checkNotNull(
                    allMessages.lastGsmMatching { gsm ->
                        gsm.annotationsList.any { AnnotationType.ChoiceResult in it.typeList }
                    },
                ) { "No ChoiceResult annotation emitted" }
                    .annotationsList
                    .annotation(AnnotationType.ChoiceResult)
            assertSoftly {
                human.battlefield.card("Patchwork Banner").chosenType shouldBe "Goblin"
                choiceResult.detailInt(DetailKeys.CHOICE_VALUE) shouldBe goblinId
                choiceResult.detailInt(DetailKeys.CHOICE_DOMAIN) shouldBe StaticList.SubTypes.number
            }
        }

        // protocol: ChoiceResult.transient, ChoiceResult.domain-static-list, LinkInfo.subtype-shape
        session(
            "Patchwork Banner static subtype choice emits ChoiceResult and LinkInfo",
            puzzleFile = "data/puzzles/patchwork-banner-static-choice.pzl",
            allowPromptOptionGaps = true,
        ) {
            castSpellUntilSelectNReq("Patchwork Banner")
            val goblinId = StaticChoiceIds.subtypeIdFor("Goblin")!!
            respondToSelectN(listOf(goblinId))
            passUntilResolved()

            val choiceResult =
                checkNotNull(
                    allMessages.lastGsmMatching { gsm ->
                        gsm.annotationsList.any { AnnotationType.ChoiceResult in it.typeList }
                    },
                ) { "No ChoiceResult annotation emitted" }
                    .annotationsList
                    .annotation(AnnotationType.ChoiceResult)
            val linkInfo =
                checkNotNull(
                    allMessages.lastGsmMatching { gsm ->
                        gsm.persistentAnnotationsList.any { AnnotationType.LinkInfo in it.typeList }
                    },
                ) { "No persistent LinkInfo annotation emitted" }
                    .persistentAnnotationsList
                    .annotation(AnnotationType.LinkInfo)

            assertSoftly {
                // Arena's subtype enum has no value for some of Forge's creature types; they are counted, not shown.
                bridge.promptOptionGaps().map { it.gap }.toSet() shouldBe setOf(PromptOptionGap.UnmappedValue)
                choiceResult.detailInt(DetailKeys.CHOICE_VALUE) shouldBe goblinId
                choiceResult.detailInt(DetailKeys.CHOICE_DOMAIN) shouldBe 5
                allMessages.allPersistentAnnotations().none { AnnotationType.ChoiceResult in it.typeList } shouldBe true
                linkInfo.affectedIdsList shouldBe listOf(6, goblinId)
                linkInfo.detailString(DetailKeys.CHOOSE_LINK_TYPE) shouldBe "Type"
                linkInfo.detailInt(DetailKeys.SOURCE_ABILITY_GRPID) shouldBe 176647
            }
        }

        session(
            "Heraldic Banner static color choice emits ChoiceResult and LinkInfo",
            puzzleFile = "data/puzzles/heraldic-banner-static-choice.pzl",
        ) {
            castSpellUntilSelectNReq("Heraldic Banner")
            val redId = StaticChoiceIds.colorIdForName("Red")!!
            respondToSelectN(listOf(redId))
            passUntilResolved()

            val choiceResult =
                checkNotNull(
                    allMessages.lastGsmMatching { gsm ->
                        gsm.annotationsList.any { AnnotationType.ChoiceResult in it.typeList }
                    },
                ) { "No ChoiceResult annotation emitted" }
                    .annotationsList
                    .annotation(AnnotationType.ChoiceResult)
            val linkInfo =
                checkNotNull(
                    allMessages.lastGsmMatching { gsm ->
                        gsm.persistentAnnotationsList.any { AnnotationType.LinkInfo in it.typeList }
                    },
                ) { "No persistent LinkInfo annotation emitted" }
                    .persistentAnnotationsList
                    .annotation(AnnotationType.LinkInfo)

            assertSoftly {
                choiceResult.detailInt(DetailKeys.CHOICE_VALUE) shouldBe redId
                choiceResult.detailInt(DetailKeys.CHOICE_DOMAIN) shouldBe 6
                linkInfo.affectedIdsList shouldBe listOf(redId)
                linkInfo.detailString(DetailKeys.CHOOSE_LINK_TYPE) shouldBe "Color"
                linkInfo.detailInt(DetailKeys.SOURCE_ABILITY_GRPID) shouldBe 88237
            }
        }
    })

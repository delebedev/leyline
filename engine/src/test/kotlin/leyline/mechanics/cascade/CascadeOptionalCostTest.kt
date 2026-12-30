package leyline.mechanics.cascade

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.bridge.coord.GameLoopPoller
import leyline.bridge.handoff.PromptCallStatus
import leyline.bridge.types.SeatId
import leyline.config.CostChoicePresentation
import leyline.config.EngineSettings
import leyline.game.mapping.PromptIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.hasDetail
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import forge.game.zone.ZoneType as ForgeZoneType

private const val PUZZLE = "data/puzzles/cascade-kicker.pzl"

/** The cascade board, with Pawpatch Recruit (offspring) to cast from hand first. */
private val OFFSPRING_FIRST =
    """
    [metadata]
    Name:Cascade into a kicker spell after an offspring cast
    Goal:Survive
    Turns:5
    Difficulty:Easy
    Description:Cast Pawpatch Recruit without offspring, then Bloodbraid Elf cascades into Burst Lightning.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Pawpatch Recruit;Bloodbraid Elf
    humanbattlefield=Mountain;Mountain;Mountain;Mountain;Mountain;Mountain;Forest;Forest;Forest;Forest
    humanlibrary=Burst Lightning;Forest;Forest;Mountain;Mountain;Forest;Mountain
    ailibrary=Forest;Forest;Forest;Forest;Forest;Forest
    """.trimIndent()

private fun MatchFlowHarness.untappedLands(): Int = human.getZone(ForgeZoneType.Battlefield).cards.count { it.isLand && !it.isTapped }

/** Accept the cascade cast; the next request asks for Burst Lightning's optional costs. */
private fun MatchFlowHarness.castCascadedSpell() {
    holdNextOptionalAction()
    castSpellByName("Bloodbraid Elf") shouldBe true
    passUntil(maxPasses = 8) {
        allMessages.any { it.hasActionsAvailableReq() && it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL } ||
            allMessages.any { it.type == GREMessageType.OptionalActionMessage_695e }
    } shouldBe true
    respondToOptionalAction(accept = true)
}

/**
 * A spell cast while cascade resolves asks for its optional costs as a spell cast from hand
 * does; only its mana cost is waived, so a chosen kicker is paid.
 */
class CascadeOptionalCostTest :
    SessionTest({

        session(
            "cascaded spell asks for its kicker; kicked it deals 4",
            forgeCatalog = true,
            puzzleFile = PUZZLE,
            costChoicePresentation = CostChoicePresentation.ForgeText,
        ) {
            castCascadedSpell()
            val message = allMessages.last { it.hasCastingTimeOptionsReq() }
            val cto = message.castingTimeOptionsReq
            assertSoftly {
                message.prompt.promptId shouldBe PromptIds.CASTING_TIME_OPTIONS
                message.allowCancel shouldBe AllowCancel.Abort
                message.allowUndo shouldBe true
                cto.castingTimeOptionReqList shouldHaveSize 2
                cto.castingTimeOptionReqList[0].castingTimeOptionType shouldBe CastingTimeOptionType.Kicker
                cto.castingTimeOptionReqList[1].castingTimeOptionType shouldBe CastingTimeOptionType.Done
                cto.castingTimeOptionReqList[1].isRequired shouldBe true
                val kicker = cto.castingTimeOptionReqList[0]
                bridge.cardRepository.findAbilityLocalization(kicker.grpId)?.keyword shouldBe "Kicker"
                kicker.prompt.parametersList
                    .single { it.parameterName == "Cost" }
                    .stringValue shouldBe "Kicker – {4}"
                val source = cto.castingTimeOptionReqList[0].affectedId
                cto.castingTimeOptionReqList.map { option ->
                    option.prompt.parametersList
                        .single { it.parameterName == "CastEffectV1" }
                        .stringValue
                } shouldBe listOf("$source:4:0", "$source:2:0")
            }
            respondToOptionalCost(cto.castingTimeOptionReqList[0].ctoId)
            selectTargets(listOf(OPPONENT_SEAT))
            passUntilResolved()
            assertSoftly {
                ai.life shouldBe 16
                // Bloodbraid Elf's four and the kicker's four leave one of the nine lands.
                untappedLands() shouldBe 1
                allMessages
                    .persistentAnnotationsOfType(AnnotationType.CastingTimeOption)
                    .any { it.hasDetail("kickerAbilityGrpId") } shouldBe true
            }
        }

        session("cascaded spell answered Done is cast unkicked", forgeCatalog = true, puzzleFile = PUZZLE) {
            castCascadedSpell()
            allMessages.any { it.hasCastingTimeOptionsReq() } shouldBe true
            respondToOptionalCost(0)
            selectTargets(listOf(OPPONENT_SEAT))
            passUntilResolved()
            assertSoftly {
                ai.life shouldBe 18
                untappedLands() shouldBe 5
            }
        }

        session("cancelling the optional-cost request withdraws the cascaded cast", forgeCatalog = true, puzzleFile = PUZZLE) {
            castCascadedSpell()
            allMessages.any { it.hasCastingTimeOptionsReq() } shouldBe true
            cancelAction()
            passUntil(maxPasses = 8) { game().stackZone.isEmpty } shouldBe true
            assertSoftly {
                ai.life shouldBe 20
                bridge
                    .promptBridge(SeatId(1))
                    .history
                    .last { it.promptType == "optional_costs" }
                    .result shouldBe emptyList()
                human.getZone(ForgeZoneType.Library).cards.any { it.name == "Burst Lightning" } shouldBe true
                human.getZone(ForgeZoneType.Battlefield).cards.any { it.name == "Bloodbraid Elf" } shouldBe true
            }
        }

        session(
            "a priority cast with only an offspring row does not answer a later cascade",
            forgeCatalog = true,
            puzzle = OFFSPRING_FIRST,
        ) {
            castSpellByName("Pawpatch Recruit") shouldBe true
            allMessages
                .last { it.hasCastingTimeOptionsReq() }
                .castingTimeOptionsReq.castingTimeOptionReqList
                .any { it.castingTimeOptionType == CastingTimeOptionType.Done } shouldBe true
            respondToOptionalCost(0)
            passUntilResolved()
            val beforeCascade = messageSnapshot()
            castCascadedSpell()
            messagesSince(beforeCascade).any { it.hasCastingTimeOptionsReq() } shouldBe true
        }

        test("an unanswered optional-cost request leaves the cascaded spell unkicked") {
            val h =
                MatchFlowHarness(
                    engineSettings =
                        EngineSettings(
                            aiSpeed = 0.0,
                            bridgeTimeoutMs = 3_000L,
                            promptFailsafeMs = 3_000L,
                            aiTurnWaitMs = 500L,
                            mulliganWaitMs = 500L,
                        ),
                )
            try {
                h.connect(puzzleResource = PUZZLE)
                h.run {
                    castCascadedSpell()
                    allMessages.any { it.hasCastingTimeOptionsReq() } shouldBe true
                    GameLoopPoller.awaitCondition(timeoutMs = 20_000L) {
                        drainSink()
                        bridge.promptBridge(SeatId(1)).history.any { it.outcome == PromptCallStatus.TIMEOUT }
                    }
                    selectTargets(listOf(OPPONENT_SEAT))
                    passUntilResolved()
                    ai.life shouldBe 18
                }
            } finally {
                h.shutdown()
            }
        }
    })

package leyline.game.bundle

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.UnitTag
import leyline.bridge.handoff.BlockingInteraction
import leyline.bridge.types.ForgeCardId
import leyline.game.mapping.PromptIds
import leyline.game.state.ProjectionState

class BlockingInteractionMaterializerTest :
    FunSpec({
        tags(UnitTag)

        test("caps blocker damage at the attacker's available damage") {
            val prepared =
                BlockingInteractionMaterializer(seatId = 1).damage(
                    prior = ProjectionState.initial(),
                    counter = LogicalSequencePlanner(),
                    interaction =
                        BlockingInteraction.Damage.of(
                            attackerId = ForgeCardId(1),
                            blockerIds = listOf(ForgeCardId(2)),
                            damageDealt = 4,
                            hasDeathtouch = false,
                            hasTrample = true,
                            hasDefender = true,
                        ),
                    blockerLethal = mapOf(ForgeCardId(2) to 5),
                )

            val assigner =
                prepared.bundle.messages
                    .single()
                    .assignDamageReq.damageAssignersList
                    .single()
            assertSoftly {
                assigner.totalDamage shouldBe 4
                assigner.assignmentsList.single().minDamage shouldBe 5
                assigner.assignmentsList.single().assignedDamage shouldBe 4
            }
        }

        test("an optional action's count or named card is the prompt's second parameter on both paths") {
            val source = ForgeCardId(1)
            val target = ForgeCardId(2)
            val materializer = BlockingInteractionMaterializer(seatId = 1)

            fun optional(
                promptId: Int,
                number: Int? = null,
                card: ForgeCardId? = null,
            ) = BlockingInteraction.Optional(
                sourceId = source,
                forceSnapshotBeforePrompt = false,
                customPromptId = promptId,
                commanderReturn = null,
                promptNumber = number,
                promptCardId = card,
            )

            fun params(prepared: BlockingInteractionMaterializer.Prepared) =
                prepared.bundle.messages
                    .single { it.hasOptionalActionMessage() }
                    .prompt
                    .let { prompt -> prompt.promptId to prompt.parametersList.map { it.parameterName to it.numberValue } }

            val tapGeneral =
                materializer.generalOptional(
                    ProjectionState.initial(),
                    LogicalSequencePlanner(),
                    optional(PromptIds.OPTIONAL_TAP_IT, card = target),
                )
            val transition = tapGeneral.transition.shouldNotBe(null)!!
            val sourceIid =
                transition.nextState.identities.keyToInstanceId
                    .getValue(source)
                    .value
            val targetIid =
                transition.nextState.identities.keyToInstanceId
                    .getValue(target)
                    .value
            val mill = optional(PromptIds.OPTIONAL_MILL_N, number = 5)
            val tap = optional(PromptIds.OPTIONAL_TAP_IT, card = target)
            assertSoftly {
                params(tapGeneral) shouldBe (PromptIds.OPTIONAL_TAP_IT to listOf("CardId" to sourceIid, "CardId" to targetIid))
                params(materializer.generalOptional(transition.nextState, LogicalSequencePlanner(), mill)) shouldBe
                    (PromptIds.OPTIONAL_MILL_N to listOf("CardId" to sourceIid, "CardId" to 5))
                params(materializer.snapshotOptional(emptyList(), LogicalSequencePlanner(), tap, transition)) shouldBe
                    (PromptIds.OPTIONAL_TAP_IT to listOf("CardId" to sourceIid, "CardId" to targetIid))
                params(materializer.snapshotOptional(emptyList(), LogicalSequencePlanner(), mill, transition)) shouldBe
                    (PromptIds.OPTIONAL_MILL_N to listOf("CardId" to sourceIid, "CardId" to 5))
            }
            // A named card the projection does not carry is a fault, not a prompt without its card.
            shouldThrow<IllegalStateException> {
                materializer.snapshotOptional(
                    emptyList(),
                    LogicalSequencePlanner(),
                    optional(PromptIds.OPTIONAL_TAP_IT, card = ForgeCardId(3)),
                    transition,
                )
            }
        }
    })

package leyline.behavior.annotations.controllerchanged

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.codes.DetailKeys
import leyline.game.mapping.ZoneIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.gameStateMessages
import leyline.tooling.headless.ScriptedAction
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CardMechanicType
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.ParameterType
import wotc.mtgo.gre.external.messaging.Messages.Phase
import wotc.mtgo.gre.external.messaging.Messages.Step

private const val BLACKSTAFF = "The Blackstaff of Waterdeep"
private const val COOKIE = "Tough Cookie"
private const val FOOD = "Food Token"
private const val CLAIM = "Claim the Firstborn"
private const val INITIATE = "Hopeful Initiate"
private const val IDOL = "Guardian Idol"

class ContinuousEffectLifecycleTest :
    SessionTest({
        session(
            "the two animations name their own sources and retire with their respective layer changes",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=$BLACKSTAFF;$COOKIE;T:c_a_food_sac;$IDOL;Island;Island;Forest;Forest;Forest;Island;Island
                humanlibrary=Forest;Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain;Mountain
                """.trimIndent(),
            fullControl = true,
            turns = 8,
        ) {
            val blackstaff = human.battlefield.iid(BLACKSTAFF)
            val cookie = human.battlefield.iid(COOKIE)
            val food = human.battlefield.iid(FOOD)
            val idol = human.battlefield.iid(IDOL)
            val firstTurn = turn()
            val beforeBlackstaff = messageSnapshot()
            val (cookieRows, cookieStack) = animate(BLACKSTAFF, blackstaff, cookie)
            val blackstaffFrames = messagesSince(beforeBlackstaff).gameStateMessages()
            val submitted = blackstaffFrames.flatMap { it.targetRows(cookieStack, cookie) }.distinct().single()
            val standing = blackstaffFrames.flatMap { it.targetRows(blackstaff, cookie) }.distinct().single()
            // protocol: TargetSpec.tapped-source-rehome
            standing shouldBe submitted.toBuilder().setAffectorId(blackstaff).build()
            val beforeCookie = messageSnapshot()
            val (foodRows, foodStack) = animate(COOKIE, cookie, food)
            val cookieFrames = messagesSince(beforeCookie).gameStateMessages()
            val foodTarget = cookieFrames.flatMap { it.targetRows(foodStack, food) }.distinct().single()
            val foodBirth = cookieFrames.single { frame -> foodRows.any(frame::introduces) }
            assertSoftly {
                foodBirth.diffDeletedPersistentAnnotationIdsList shouldContain foodTarget.id
                foodBirth.targetRows(cookie, food) shouldBe emptyList()
            }
            val (idolRows, idolStack) = animate(IDOL, idol, idol, hasTarget = false, hasSubtype = true)

            val cold = coldState()
            assertSoftly {
                cold.effectRows(cookie) shouldBe cookieRows
                cold.effectRows(food) shouldBe foodRows
                cold.effectRows(idol) shouldBe idolRows
                cold.targetRows(blackstaff, cookie) shouldBe listOf(standing)
                cold.gameObjectsList
                    .single { it.instanceId == cookie }
                    .power.value shouldBe 4
                cold.gameObjectsList
                    .single { it.instanceId == food }
                    .power.value shouldBe 4
            }

            val beforeFoodExpiry = messageSnapshot()
            passUntilTurn(firstTurn + 1)
            turn() shouldBe firstTurn + 1
            val changed = messagesSince(beforeFoodExpiry).gameStateMessages().single { it.retires(foodRows) }
            // protocol: ModifiedType.expiry-destroys
            // protocol: LayeredEffectCreated.artifact-animation-retirement-source
            assertSoftly {
                changed.assertRetiredAnimation(foodRows, foodStack, cookie)
                changed.assertRetiredAnimation(idolRows, idolStack, idol)
                changed.gameObjectsList.single { it.instanceId == food }.cardTypesList shouldBe listOf(CardType.Artifact_a80b)
                changed.diffDeletedPersistentAnnotationIdsList.intersect(cookieRows.map { it.id }.toSet()) shouldBe emptySet()
            }
            awaitOptionalUntap(blackstaff, reconnect = true)
            assertSoftly {
                accumulator.objects
                    .getValue(cookie)
                    .power.value shouldBe 4
                bridge.viewerProjectionCursor().fullState!!.effectRows(cookie) shouldBe cookieRows
                bridge.viewerProjectionCursor().fullState!!.targetRows(blackstaff, cookie) shouldBe listOf(standing)
            }
            val beforeKeep = messageSnapshot()
            // protocol: OptionalActionMessage.resp-binary
            respondToOptionalAction(accept = false)
            assertSoftly {
                accumulator.objects.getValue(blackstaff).isTapped shouldBe true
                accumulator.objects
                    .getValue(cookie)
                    .power.value shouldBe 4
                messagesSince(beforeKeep).gameStateMessages().any { it.retires(cookieRows) } shouldBe false
            }
            awaitOptionalUntap(blackstaff)
            assertSoftly {
                bridge.viewerProjectionCursor().fullState!!.effectRows(cookie) shouldBe cookieRows
                bridge.viewerProjectionCursor().fullState!!.targetRows(blackstaff, cookie) shouldBe listOf(standing)
            }
            val beforeAnswer = messageSnapshot()
            respondToOptionalAction(accept = true)
            passUntil {
                accumulator.objects
                    .getValue(cookie)
                    .power.value == 2
            }.shouldBeTrue()
            val reverted = messagesSince(beforeAnswer).gameStateMessages().single { it.retires(cookieRows) }
            // protocol: TargetSpec.tapped-source-retirement
            assertSoftly {
                reverted.assertRetiredAnimation(cookieRows, cookieStack, blackstaff)
                reverted.diffDeletedPersistentAnnotationIdsList shouldContain standing.id
                accumulator.objects.getValue(blackstaff).isTapped shouldBe false
                reverted.gameObjectsList
                    .single { it.instanceId == cookie }
                    .power.value shouldBe 2
                coldState().effectRows(cookie) shouldBe emptyList()
            }

            val beforeAlreadyUntapped = messageSnapshot()
            passUntilTurn(firstTurn + 6, maxPasses = 35)
            assertSoftly {
                turn() shouldBe firstTurn + 6
                messagesSince(beforeAlreadyUntapped).none { it.hasOptionalActionMessage() } shouldBe true
            }
        }

        session(
            "temporary control keeps the resolving spell instance until the creature returns",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Mountain
                humanhand=$CLAIM
                humanlibrary=Forest;Forest;Forest
                aibattlefield=$INITIATE|Tapped
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
            fullControl = true,
            turns = 2,
        ) {
            val initiate = ai.battlefield.iid(INITIATE)
            val firstTurn = turn()
            val before = messageSnapshot()
            castSpellByName(CLAIM).shouldBeTrue()
            selectTargets(listOf(initiate))
            passUntilResolved()
            val birth = messagesSince(before).gameStateMessages().single { state -> state.controlRows(initiate).any(state::introduces) }
            val control = birth.controlRows(initiate).single()
            val over = birth.annotationsList.single { AnnotationType.ResolutionComplete in it.typeList }
            val stackId = over.affectorId
            // protocol: ControllerChanged.temporary-spell-source
            assertSoftly {
                control.affectorId shouldBe stackId
                control.detailsList.map { it.key } shouldBe listOf(DetailKeys.EFFECT_ID)
                birth.assertBorn(listOf(control), stackId)
                birth.annotationsList.single { AnnotationType.ControllerChanged in it.typeList }.affectorId shouldBe stackId
                birth.gameObjectsList.single { it.instanceId == initiate }.controllerSeatId shouldBe 1
                val cold = coldState()
                cold.controlRows(initiate) shouldBe listOf(control)
                (stackId in cold.zonesList.single { it.zoneId == ZoneIds.LIMBO }.objectInstanceIdsList) shouldBe true
            }

            val beforeReturn = messageSnapshot()
            passUntilTurn(firstTurn + 1)
            turn() shouldBe firstTurn + 1
            val returned = messagesSince(beforeReturn).gameStateMessages().single { it.retires(listOf(control)) }
            // protocol: ControllerChanged.temporary-spell-retirement
            assertSoftly {
                returned.assertDestroyed(listOf(control), stackId)
                returned.gameObjectsList.single { it.instanceId == initiate }.controllerSeatId shouldBe 2
                coldState().controlRows(initiate) shouldBe emptyList()
            }
        }

        session(
            "temporary control keeps its layer while a borrowed creature is phased out",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Mountain;Island
                humanhand=$CLAIM;Slip Out the Back
                humanlibrary=Forest;Forest;Forest
                aibattlefield=$INITIATE|Tapped
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
            fullControl = true,
            turns = 2,
        ) {
            val initiate = ai.battlefield.iid(INITIATE)
            val nextTurn = turn() + 1
            castSpellByName(CLAIM).shouldBeTrue()
            selectTargets(listOf(initiate))
            passUntilResolved()
            val control = coldState().controlRows(initiate).single()

            val beforePhase = messageSnapshot()
            castSpellByName("Slip Out the Back").shouldBeTrue()
            selectTargets(listOf(initiate))
            passUntilResolved()
            val phaseFrame =
                messagesSince(beforePhase).gameStateMessages().single { state ->
                    state.annotationsList.any { AnnotationType.PhasedOut_af5a in it.typeList && initiate in it.affectedIdsList }
                }
            assertSoftly {
                phaseFrame.gameObjectsList.single { it.instanceId == initiate }.zoneId shouldBe ZoneIds.PHASED_OUT
                coldState().controlRows(initiate) shouldBe listOf(control)
            }

            val beforeReturn = messageSnapshot()
            passUntilTurn(nextTurn)
            turn() shouldBe nextTurn
            val retirement = messagesSince(beforeReturn).gameStateMessages().single { it.retires(listOf(control)) }
            retirement.assertDestroyed(listOf(control), control.affectorId)
            coldState().controlRows(initiate) shouldBe emptyList()
        }

        session(
            "a control aura and a temporary spell both retire after the aura leaves and its target returns",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Island;Island;Island;Island;Island;Island;Mountain;Forest;Forest
                humanhand=In Bolas's Clutches;$CLAIM;Naturalize
                humanlibrary=Forest;Forest;Forest
                aibattlefield=$INITIATE|Tapped
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
            fullControl = true,
            turns = 2,
        ) {
            val initiate = ai.battlefield.iid(INITIATE)
            val nextTurn = turn() + 1
            castSpellByName("In Bolas's Clutches").shouldBeTrue()
            selectTargets(listOf(initiate))
            passUntilResolved()
            val auraRow = coldState().controlRows(initiate).single()
            val aura = human.battlefield.iid("In Bolas's Clutches")

            castSpellByName(CLAIM).shouldBeTrue()
            selectTargets(listOf(initiate))
            passUntilResolved()
            val rows = coldState().controlRows(initiate)
            rows shouldHaveSize 2

            val beforeRemoval = messageSnapshot()
            castSpellByName("Naturalize").shouldBeTrue()
            selectTargets(listOf(aura))
            passUntilResolved()
            accumulator.objects.getValue(initiate).controllerSeatId shouldBe 1
            messagesSince(beforeRemoval).gameStateMessages().single { it.retires(listOf(auraRow)) }
            val spellRow = rows.single { it.id != auraRow.id }

            val beforeReturn = messageSnapshot()
            passUntilTurn(nextTurn)
            turn() shouldBe nextTurn
            val returned = messagesSince(beforeReturn).gameStateMessages().single { it.retires(listOf(spellRow)) }
            assertSoftly {
                returned.assertDestroyed(listOf(spellRow), spellRow.affectorId)
                returned.gameObjectsList.single { it.instanceId == initiate }.controllerSeatId shouldBe 2
                coldState().controlRows(initiate) shouldBe emptyList()
            }
        }

        session(
            "an Aura added during temporary control does not report a new steal when it later releases the creature",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Island;Island;Island;Island;Island;Island;Mountain;Forest;Forest
                humanhand=$CLAIM;In Bolas's Clutches;Naturalize
                humanlibrary=Forest;Forest;Forest
                aibattlefield=$INITIATE|Tapped
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
            fullControl = true,
            turns = 3,
        ) {
            val initiate = ai.battlefield.iid(INITIATE)
            val nextTurn = turn() + 1
            castSpellByName(CLAIM).shouldBeTrue()
            selectTargets(listOf(initiate))
            passUntilResolved()
            val claim = coldState().controlRows(initiate).single()

            castSpellByName("In Bolas's Clutches").shouldBeTrue()
            selectTargets(listOf(initiate))
            passUntilResolved()
            val aura = human.battlefield.iid("In Bolas's Clutches")
            val beforeExpiry = messageSnapshot()
            passUntilTurn(nextTurn)
            val expiry = messagesSince(beforeExpiry).gameStateMessages().single { it.retires(listOf(claim)) }
            assertSoftly {
                turn() shouldBe nextTurn
                expiry.assertDestroyed(listOf(claim), claim.affectorId)
                accumulator.objects.getValue(initiate).controllerSeatId shouldBe 1
            }

            castSpellByName("Naturalize").shouldBeTrue()
            selectTargets(listOf(aura))
            passUntilResolved()
            assertSoftly {
                accumulator.objects.getValue(initiate).controllerSeatId shouldBe 2
                coldState().controlRows(initiate) shouldBe emptyList()
            }
        }

        session(
            "a control Aura retires when removed even if temporary control already returned the creature to its owner",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Island;Island;Island;Island;Island;Island;Forest;Forest
                humanhand=In Bolas's Clutches;Naturalize
                humanlibrary=Forest;Forest;Forest
                aihand=Act of Treason
                aibattlefield=$INITIATE|Tapped;Mountain;Mountain;Mountain
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
            aiScript = listOf(ScriptedAction.CastSpell("Act of Treason")),
            fullControl = true,
            turns = 3,
        ) {
            val initiate = ai.battlefield.iid(INITIATE)
            val nextHumanTurn = turn() + 2
            castSpellByName("In Bolas's Clutches").shouldBeTrue()
            selectTargets(listOf(initiate))
            passUntilResolved()
            val aura = human.battlefield.iid("In Bolas's Clutches")
            val auraLayer = coldState().controlRows(initiate).single()
            passUntil { accumulator.objects.getValue(initiate).controllerSeatId == 2 }.shouldBeTrue()
            coldState().controlRows(initiate) shouldHaveSize 2

            val beforeRemoval = messageSnapshot()
            castSpellByName("Naturalize").shouldBeTrue()
            selectTargets(listOf(aura))
            passUntilResolved()
            val removal = messagesSince(beforeRemoval).gameStateMessages().single { it.retires(listOf(auraLayer)) }
            removal.annotationsList.single { AnnotationType.LayeredEffectDestroyed in it.typeList }.affectedIdsList shouldBe
                listOf(auraLayer.effectId())
            passUntilTurn(nextHumanTurn)
            turn() shouldBe nextHumanTurn
            assertSoftly {
                accumulator.objects.getValue(initiate).controllerSeatId shouldBe 2
                coldState().controlRows(initiate) shouldBe emptyList()
            }
        }

        session(
            "Sower's control row retires when it leaves during temporary control",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Island;Island;Island;Island;Mountain;Swamp;Swamp;Swamp
                humanhand=Sower of Temptation;$CLAIM;Murder
                humanlibrary=Forest;Forest;Forest
                aibattlefield=$INITIATE|Tapped
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
            fullControl = true,
            turns = 2,
        ) {
            val initiate = ai.battlefield.iid(INITIATE)
            val nextTurn = turn() + 1
            castSpellByName("Sower of Temptation").shouldBeTrue()
            passUntilResolved()
            selectTargets(listOf(initiate))
            passUntil { accumulator.objects.getValue(initiate).controllerSeatId == 1 }.shouldBeTrue()
            val sower = human.battlefield.iid("Sower of Temptation")
            val sowerLayer = coldState().controlRows(initiate).single()

            castSpellByName(CLAIM).shouldBeTrue()
            selectTargets(listOf(initiate))
            passUntilResolved()
            val layers = coldState().controlRows(initiate)
            layers shouldHaveSize 2

            val beforeRemoval = messageSnapshot()
            castSpellByName("Murder").shouldBeTrue()
            selectTargets(listOf(sower))
            passUntilResolved()
            accumulator.objects.getValue(initiate).controllerSeatId shouldBe 1
            val removal = messagesSince(beforeRemoval).gameStateMessages().single { it.retires(listOf(sowerLayer)) }
            removal.annotationsList.single { AnnotationType.LayeredEffectDestroyed in it.typeList }.affectedIdsList shouldBe
                listOf(sowerLayer.effectId())

            val spellLayer = layers.single { it.id != sowerLayer.id }
            val beforeReturn = messageSnapshot()
            passUntilTurn(nextTurn)
            val returned = messagesSince(beforeReturn).gameStateMessages().single { it.retires(listOf(spellLayer)) }
            assertSoftly {
                turn() shouldBe nextTurn
                returned.assertDestroyed(listOf(spellLayer), spellLayer.affectorId)
                returned.gameObjectsList.single { it.instanceId == initiate }.controllerSeatId shouldBe 2
                coldState().controlRows(initiate) shouldBe emptyList()
            }
        }

        session(
            "Sower taking an already borrowed creature does not report a steal when it later leaves",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Island;Island;Island;Island;Mountain;Swamp;Swamp;Swamp
                humanhand=$CLAIM;Sower of Temptation;Murder
                humanlibrary=Forest;Forest;Forest
                aibattlefield=$INITIATE|Tapped
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
            fullControl = true,
            turns = 3,
        ) {
            val initiate = ai.battlefield.iid(INITIATE)
            val nextTurn = turn() + 1
            castSpellByName(CLAIM).shouldBeTrue()
            selectTargets(listOf(initiate))
            passUntilResolved()
            val claim = coldState().controlRows(initiate).single()

            castSpellByName("Sower of Temptation").shouldBeTrue()
            passUntilResolved()
            selectTargets(listOf(initiate))
            passUntil { game().stack.isEmpty }.shouldBeTrue()
            val sower = human.battlefield.iid("Sower of Temptation")
            val beforeExpiry = messageSnapshot()
            passUntilTurn(nextTurn)
            val expiry = messagesSince(beforeExpiry).gameStateMessages().single { it.retires(listOf(claim)) }
            assertSoftly {
                turn() shouldBe nextTurn
                expiry.assertDestroyed(listOf(claim), claim.affectorId)
                accumulator.objects.getValue(initiate).controllerSeatId shouldBe 1
            }

            val beforeReturn = messageSnapshot()
            castSpellByName("Murder").shouldBeTrue()
            selectTargets(listOf(sower))
            passUntilResolved()
            val returnFrames = messagesSince(beforeReturn).gameStateMessages()
            assertSoftly {
                accumulator.objects.getValue(initiate).controllerSeatId shouldBe 2
                coldState().controlRows(initiate) shouldBe emptyList()
                returnFrames.flatMap { it.annotationsList }.filter { AnnotationType.LayeredEffectCreated in it.typeList } shouldBe
                    emptyList()
            }
        }

        session(
            "Sower's row retires when it leaves even if a temporary spell returned the creature to its owner",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Island;Island;Island;Island;Swamp;Swamp;Swamp
                humanhand=Sower of Temptation;Murder
                humanlibrary=Forest;Forest;Forest
                aihand=Act of Treason
                aibattlefield=Gigantosaurus|Tapped;Mountain;Mountain;Mountain
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
            aiScript = listOf(ScriptedAction.CastSpell("Act of Treason")),
            fullControl = true,
            turns = 3,
        ) {
            val giant = ai.battlefield.iid("Gigantosaurus")
            val nextHumanTurn = turn() + 2
            castSpellByName("Sower of Temptation").shouldBeTrue()
            passUntilResolved()
            selectTargets(listOf(giant))
            passUntil { accumulator.objects.getValue(giant).controllerSeatId == 1 }.shouldBeTrue()
            val sower = human.battlefield.iid("Sower of Temptation")
            val sowerLayer = coldState().controlRows(giant).single()
            passUntil { accumulator.objects.getValue(giant).controllerSeatId == 2 }.shouldBeTrue()
            coldState().controlRows(giant) shouldHaveSize 2

            val beforeRemoval = messageSnapshot()
            castSpellByName("Murder").shouldBeTrue()
            selectTargets(listOf(sower))
            passUntilResolved()
            val removal = messagesSince(beforeRemoval).gameStateMessages().single { it.retires(listOf(sowerLayer)) }
            removal.annotationsList.single { AnnotationType.LayeredEffectDestroyed in it.typeList }.affectedIdsList shouldBe
                listOf(sowerLayer.effectId())
            passUntilTurn(nextHumanTurn)
            assertSoftly {
                turn() shouldBe nextHumanTurn
                accumulator.objects.getValue(giant).controllerSeatId shouldBe 2
                coldState().controlRows(giant) shouldBe emptyList()
            }
        }

        session(
            "a creature that dies while borrowed loses the control layer in its departure frame",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Mountain;Swamp
                humanhand=$CLAIM;Fatal Push
                humanlibrary=Forest;Forest
                aibattlefield=$INITIATE
                ailibrary=Forest;Forest
                """.trimIndent(),
            fullControl = true,
        ) {
            val initiate = ai.battlefield.iid(INITIATE)
            val beforeClaim = messageSnapshot()
            castSpellByName(CLAIM).shouldBeTrue()
            selectTargets(listOf(initiate))
            passUntilResolved()
            val control =
                messagesSince(beforeClaim)
                    .gameStateMessages()
                    .flatMap { it.controlRows(initiate) }
                    .distinct()
                    .single()
            val beforePush = messageSnapshot()
            castSpellByName("Fatal Push").shouldBeTrue()
            selectTargets(listOf(initiate))
            passUntilResolved()
            val death = messagesSince(beforePush).gameStateMessages().single { it.retires(listOf(control)) }
            val graveyardId = ai.graveyard.iid(INITIATE)
            assertSoftly {
                death.assertDestroyed(listOf(control), control.affectorId)
                death.annotationsList
                    .single {
                        AnnotationType.ObjectIdChanged in it.typeList && it.detailInt(DetailKeys.ORIG_ID) == initiate
                    }.detailInt(DetailKeys.NEW_ID) shouldBe graveyardId
                coldState().controlRows(graveyardId) shouldBe emptyList()
            }
        }
    })

private fun MatchFlowHarness.awaitOptionalUntap(
    permanent: Int,
    reconnect: Boolean = false,
) {
    val before = messageSnapshot()
    holdNextOptionalAction()
    passUntil(maxPasses = 35) {
        messagesSince(before).any { it.hasOptionalActionMessage() || it.hasSelectNReq() }
    }.shouldBeTrue()
    val messages = messagesSince(before)
    val request = messages.single { it.hasOptionalActionMessage() || it.hasSelectNReq() }
    val precedingState = messages[messages.indexOf(request) - 1].gameStateMessage
    assertOptionalUntap(precedingState, request, permanent)

    if (reconnect) {
        val beforeReconnect = messageSnapshot()
        reconnectLocalSeat()
        val replay = messagesSince(beforeReconnect)
        val reissued = replay.single { it.hasOptionalActionMessage() }
        val full = replay[replay.indexOf(reissued) - 1].gameStateMessage
        assertSoftly {
            full.type shouldBe GameStateType.Full
            reissued.msgId shouldNotBe request.msgId
            assertOptionalUntap(full, reissued, permanent)
        }
    }
}

private fun assertOptionalUntap(
    precedingState: GameStateMessage,
    request: GREToClientMessage,
    permanent: Int,
) {
    request.type shouldBe GREMessageType.OptionalActionMessage_695e
    // protocol: OptionalActionMessage.untap-for-turn-prompt, OptionalActionMessage.untap-for-turn-payload
    // protocol: OptionalActionMessage.untap-for-turn-window
    assertSoftly {
        request.systemSeatIdsList shouldBe listOf(1)
        request.allowCancel shouldBe AllowCancel.No_a526
        request.allowUndo shouldBe false
        request.prompt.promptId shouldBe 137
        request.prompt.parametersList.single().let {
            it.parameterName shouldBe "CardId"
            it.type shouldBe ParameterType.Number
            it.numberValue shouldBe permanent
        }
        request.optionalActionMessage.sourceId shouldBe permanent
        request.optionalActionMessage.recipientIdsList shouldBe listOf(permanent)
        request.optionalActionMessage.optionalActionTypesList shouldBe listOf(CardMechanicType.UntapPermanent)
        precedingState.gameStateId shouldBe request.gameStateId
        precedingState.pendingMessageCount shouldBe 1
        precedingState.turnInfo.phase shouldBe Phase.Beginning_a549
        precedingState.turnInfo.step shouldBe Step.Untap
        precedingState.turnInfo.decisionPlayer shouldBe 1
        precedingState.turnInfo.priorityPlayer shouldBe 0
    }
}

private fun MatchFlowHarness.animate(
    source: String,
    sourceId: Int,
    target: Int,
    hasTarget: Boolean = true,
    hasSubtype: Boolean = false,
): Pair<List<AnnotationInfo>, Int> {
    val before = messageSnapshot()
    activateAbility(source).shouldBeTrue()
    if (hasTarget) selectTargets(listOf(target))
    passUntil { game().stack.isEmpty }.shouldBeTrue()
    val birth = messagesSince(before).gameStateMessages().single { state -> state.effectRows(target).any(state::introduces) }
    val rows = birth.effectRows(target)
    val complete = birth.annotationsList.single { AnnotationType.ResolutionComplete in it.typeList }
    // protocol: ModifiedPower.artifact-animation-split, LayeredEffectCreated.artifact-animation-stack-source
    assertSoftly {
        rows shouldHaveSize if (hasSubtype) 4 else 3
        rows.map { it.effectId() }.distinct() shouldHaveSize rows.size
        rows.map { it.affectorId }.distinct() shouldBe listOf(sourceId)
        rows.flatMap { it.typeList }.filterNot { it == AnnotationType.LayeredEffect }.toSet() shouldBe
            setOf(AnnotationType.ModifiedType, AnnotationType.ModifiedPower, AnnotationType.ModifiedToughness)
        rows.count { AnnotationType.ModifiedType in it.typeList } shouldBe if (hasSubtype) 2 else 1
        // protocol: ModifiedType.artifact-animation-card-types, ModifiedType.artifact-animation-subtype
        rows.mapNotNull { row -> row.detailsList.singleOrNull { it.key == DetailKeys.TEMPORARY_CARD_TYPE }?.valueInt32List } shouldBe
            listOf(listOf(CardType.Artifact_a80b.number, CardType.Creature.number))
        // protocol: LayeredEffect.resolving-ability-source
        rows.map { it.detailInt(DetailKeys.SOURCE_ABILITY_GRPID) }.distinct() shouldBe listOf(complete.detailInt(DetailKeys.GRPID))
        birth.assertBorn(rows, complete.affectorId)
    }
    return rows to complete.affectorId
}

private fun MatchFlowHarness.coldState(): GameStateMessage {
    val before = messageSnapshot()
    reconnectLocalSeat()
    return messagesSince(before).gameStateMessages().first { it.type == GameStateType.Full && it.zonesCount > 0 }
}

private fun AnnotationInfo.effectId() = detailInt(DetailKeys.EFFECT_ID)

private fun GameStateMessage.effectRows(target: Int): List<AnnotationInfo> =
    persistentAnnotationsList.filter {
        target in it.affectedIdsList &&
            AnnotationType.LayeredEffect in it.typeList &&
            it.typeList.any { type ->
                type == AnnotationType.ModifiedType || type == AnnotationType.ModifiedPower || type == AnnotationType.ModifiedToughness
            }
    }

private fun GameStateMessage.controlRows(target: Int): List<AnnotationInfo> =
    persistentAnnotationsList.filter {
        target in it.affectedIdsList && AnnotationType.LayeredEffect in it.typeList && AnnotationType.ControllerChanged in it.typeList
    }

private fun GameStateMessage.targetRows(
    source: Int,
    target: Int,
): List<AnnotationInfo> =
    persistentAnnotationsList.filter {
        AnnotationType.TargetSpec in it.typeList && it.affectorId == source && it.affectedIdsList == listOf(target)
    }

private fun GameStateMessage.retires(rows: List<AnnotationInfo>): Boolean =
    diffDeletedPersistentAnnotationIdsList.containsAll(rows.map { it.id })

private fun GameStateMessage.introduces(row: AnnotationInfo): Boolean =
    annotationsList.any { AnnotationType.LayeredEffectCreated in it.typeList && row.effectId() in it.affectedIdsList }

private fun GameStateMessage.assertBorn(
    rows: List<AnnotationInfo>,
    sourceStackId: Int,
) {
    val complete = annotationsList.indexOfFirst { AnnotationType.ResolutionComplete in it.typeList && it.affectorId == sourceStackId }
    for (row in rows) {
        val create = annotationsList.single { AnnotationType.LayeredEffectCreated in it.typeList && row.effectId() in it.affectedIdsList }
        assertSoftly {
            create.affectorId shouldBe sourceStackId
            annotationsList.indexOf(create) shouldBeLessThan complete
        }
    }
}

private fun GameStateMessage.assertDestroyed(
    rows: List<AnnotationInfo>,
    stackId: Int,
) {
    annotationsList
        .filter { AnnotationType.LayeredEffectDestroyed in it.typeList && it.affectorId == stackId }
        .flatMap { it.affectedIdsList }
        .intersect(rows.map { it.effectId() }.toSet()) shouldBe rows.map { it.effectId() }.toSet()
}

private fun GameStateMessage.assertRetiredAnimation(
    rows: List<AnnotationInfo>,
    stackId: Int,
    source: Int,
) {
    assertDestroyed(rows, stackId)
    // protocol: AbilityInstanceDeleted.temporary-artifact-animation
    annotationsList
        .single {
            AnnotationType.AbilityInstanceDeleted in it.typeList && it.affectedIdsList == listOf(stackId)
        }.affectorId shouldBe source
}

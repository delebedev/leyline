package leyline.behavior.annotations.copiedobject

import forge.game.keyword.Keyword
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.types.SeatId
import leyline.game.codes.DetailKeys
import leyline.game.mapping.ZoneIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class PermanentCopyOriginsTest :
    SessionTest({
        for (accept in listOf(true, false)) {
            session(
                "Omni-Changeling entry publishes a copy layer only when accepted: $accept",
                fullControl = true,
                puzzle =
                    """
                    [state]
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=Omni-Changeling;Unsummon;Unsummon
                    humanbattlefield=Glorious Anthem;Island;Island;Island;Island;Island;Island;Island
                    humanlibrary=Island;Island;Island
                    aibattlefield=Grizzly Bears
                    ailibrary=Forest;Forest;Forest
                    """.trimIndent(),
            ) {
                watchOtherSeat()
                val omni = human.hand.card("Omni-Changeling")
                val handIid = human.hand.iid(omni)
                val original = accumulator.objects.getValue(handIid).grpId
                val bears = ai.battlefield.iid("Grizzly Bears")
                val copied = accumulator.objects.getValue(bears).grpId
                holdNextOptionalAction()
                check(castSpellByName("Omni-Changeling"))
                check(passUntil { allMessages.lastOrNull()?.hasOptionalActionMessage() == true })
                val beforeAnswer = messageSnapshot()
                respondToOptionalAction(accept)
                passUntilResolved()
                messagesSince(beforeAnswer).lastOrNull { it.hasSelectNReq() }?.let {
                    respondToSelectN(listOf(bears))
                    passUntilResolved()
                }
                val name = if (accept) "Grizzly Bears" else "Omni-Changeling"
                val entered = human.battlefield.card(name)
                val iid = human.battlefield.iid(entered)
                assertSoftly {
                    entered.id shouldBe omni.id
                    iid shouldNotBe handIid
                    entered.hasKeyword(Keyword.CHANGELING) shouldBe true
                    entered.isCloned shouldBe accept
                }
                val guest = guestStates()
                if (!accept) {
                    for (states in listOf(allMessages.gameStateMessages(), guest)) {
                        states
                            .firstBattlefieldState(iid)
                            .gameObjectsList
                            .single { it.instanceId == iid }
                            .grpId shouldBe original
                        states.flatMap { it.copyRows(iid) } shouldBe emptyList()
                    }
                } else {
                    // protocol: CopiedObject.entry-birth, CopiedObject.entry-affector, CopiedObject.entry-without-ability
                    val layers =
                        listOf(allMessages.gameStateMessages(), guest).map { states ->
                            val birth = states.firstBattlefieldState(iid)
                            states.flatMap { it.copyRows(iid) }.size shouldBe 1
                            birth.assertCopy(iid, original, copied, ENTRY_AFFECTOR, null, ENTRY_AFFECTOR)
                        }
                    val beforeDeparture = messageSnapshot()
                    bounce(bears)
                    for ((states, layer) in listOf(
                        messagesSince(beforeDeparture).gameStateMessages() to layers.first(),
                        guestStates() to layers.last(),
                    )) {
                        states.flatMap { it.diffDeletedPersistentAnnotationIdsList } shouldNotContain layer.id
                    }
                    val beforeReconnect = messageSnapshot()
                    reconnectLocalSeat()
                    val full =
                        messagesSince(
                            beforeReconnect,
                        ).gameStateMessages().first { it.type == GameStateType.Full && it.zonesCount > 0 }
                    assertSoftly {
                        ai.hand.card("Grizzly Bears").name shouldBe "Grizzly Bears"
                        full.copyRows(iid).single() shouldBe layers.first()
                        full.gameObjectsList.single { it.instanceId == iid }.overlayGrpId shouldBe copied
                        full.annotationsList.none { it.introduces(layers.first()) } shouldBe true
                    }
                    bounce(iid)
                    assertSoftly {
                        human.hand.card("Omni-Changeling").name shouldBe "Omni-Changeling"
                        assertRetired(messagesSince(beforeReconnect).gameStateMessages(), layers.first())
                        assertRetired(guestStates(), layers.last())
                    }
                }
            }
        }

        session(
            "Primal Clay's own mode adds no copy layer but does not replace a real entry copy",
            fullControl = true,
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Primal Clay;Clone
                humanbattlefield=Island;Island;Island;Island;Island;Island;Island;Island
                humanlibrary=Island;Island;Island
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            watchOtherSeat()
            val clone = human.hand.card("Clone")
            val original = accumulator.objects.getValue(human.hand.iid(clone)).grpId
            val mold = castSpellUntilCastingTimeOptionsReq("Primal Clay") { passUntilResolved() }.castingTimeOptionReqList.single().modalReq
            respondModalChoice(listOf(mold.modalOptionsList.first().grpId))
            passUntilResolved()
            val clay = human.battlefield.iid("Primal Clay")
            val copied = accumulator.objects.getValue(clay).grpId
            for (states in listOf(allMessages.gameStateMessages(), guestStates())) {
                val entry = states.firstBattlefieldState(clay)
                assertSoftly {
                    entry.gameObjectsList
                        .single { it.instanceId == clay }
                        .power.value shouldBe 3
                    states.flatMap { it.copyRows(clay) } shouldBe emptyList()
                }
            }

            holdNextOptionalAction()
            val beforeCopy = messageSnapshot()
            check(castSpellByName("Clone"))
            check(passUntil { allMessages.lastOrNull()?.hasOptionalActionMessage() == true })
            respondToOptionalAction(accept = true)
            passUntilResolved()
            if (messagesSince(beforeCopy).lastOrNull()?.hasSelectNReq() == true) {
                respondToSelectN(listOf(clay))
                passUntilResolved()
            }
            val copyMold = messagesSince(beforeCopy).single { it.hasCastingTimeOptionsReq() }.castingTimeOptionsReq
            val wall =
                copyMold.castingTimeOptionReqList
                    .single()
                    .modalReq.modalOptionsList
                    .last()
            respondModalChoice(listOf(wall.grpId))
            passUntilResolved()
            val copy = human.getZone(ZoneType.Battlefield).cards.single { it.id == clone.id }
            val iid = human.battlefield.iid(copy)
            for (states in listOf(messagesSince(beforeCopy).gameStateMessages(), guestStates())) {
                val entry = states.firstBattlefieldState(iid)
                entry.assertCopy(iid, original, copied, ENTRY_AFFECTOR, null, ENTRY_AFFECTOR)
                entry.gameObjectsList
                    .single { it.instanceId == iid }
                    .toughness.value shouldBe 6
            }
        }

        session(
            "Deepfathom Echo credits its explore trigger and keeps its counter after the copy expires",
            fullControl = true,
            turns = 4,
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Deepfathom Echo|Counters:P1P1=1;Grizzly Bears
                humanlibrary=Island;Island;Island
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            watchOtherSeat()
            val echo = human.battlefield.card("Deepfathom Echo")
            val iid = human.battlefield.iid(echo)
            val original = accumulator.objects.getValue(iid).grpId
            val copied = accumulator.objects.getValue(human.battlefield.iid("Grizzly Bears")).grpId
            holdNextOptionalAction()
            check(passUntil { allMessages.lastOrNull()?.hasOptionalActionMessage() == true })
            human.hand.card("Island").name shouldBe "Island"
            respondToOptionalAction(accept = true)
            passUntilResolved()
            assertSoftly {
                echo.name shouldBe "Grizzly Bears"
                echo.netPower shouldBe 3
            }
            val layers =
                listOf(allMessages.gameStateMessages(), guestStates()).map { states ->
                    val row = assertTriggeredCopy(states, iid, original, copied, iid)
                    val birth = states.single { it.persistentAnnotationsList.contains(row) }
                    birth.gameObjectsList
                        .single { it.instanceId == iid }
                        .power.value shouldBe 3
                    row
                }
            check(passUntil(maxPasses = 45) { !echo.isCloned })
            for ((states, layer) in listOf(allMessages.gameStateMessages(), guestStates()).zip(layers)) {
                val restored = assertRetired(states, layer).gameObjectsList.single { it.instanceId == iid }
                assertSoftly {
                    restored.grpId shouldBe original
                    restored.overlayGrpId shouldBe original
                    restored.power.value shouldBe 5
                }
            }
        }

        session(
            "Secret Invasion credits the Aura rather than the enchanted or exiled creature",
            fullControl = true,
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Secret Invasion;Disenchant
                humanbattlefield=Grizzly Bears;Island;Island;Island;Plains;Plains
                humanlibrary=Island;Island;Island
                aibattlefield=Air Elemental
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            watchOtherSeat()
            val bears = human.battlefield.card("Grizzly Bears")
            val iid = human.battlefield.iid(bears)
            val original = accumulator.objects.getValue(iid).grpId
            val target = ai.battlefield.iid("Air Elemental")
            val copied = accumulator.objects.getValue(target).grpId
            check(castSpellByName("Secret Invasion"))
            selectTargets(listOf(iid))
            check(passUntil { allMessages.lastOrNull()?.hasSelectTargetsReq() == true })
            val aura = human.battlefield.iid("Secret Invasion")
            selectTargets(listOf(target))
            check(passUntil { bears.isCloned })
            assertSoftly {
                bears.name shouldBe "Air Elemental"
                ai.exile.card("Air Elemental").name shouldBe "Air Elemental"
            }
            val local = assertTriggeredCopy(allMessages.gameStateMessages(), iid, original, copied, aura)
            val guest = assertTriggeredCopy(guestStates(), iid, original, copied, aura)
            check(castSpellByName("Disenchant"))
            selectTargets(listOf(aura))
            passUntilResolved()
            assertSoftly {
                human.graveyard.card("Secret Invasion").name shouldBe "Secret Invasion"
                human.battlefield.iid("Grizzly Bears") shouldBe iid
                ai.battlefield.card("Air Elemental").name shouldBe "Air Elemental"
                assertRetired(allMessages.gameStateMessages(), local)
                assertRetired(guestStates(), guest)
            }
        }

        session(
            "The Myriad Pools' trigger retains its battlefield source after Wasteland destroys it",
            fullControl = true,
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Gingerbrute
                humanbattlefield=The Everflowing Well|Transformed;Wasteland;Grizzly Bears
                humanlibrary=Island;Island;Island
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            watchOtherSeat()
            val pools = human.battlefield.iid("The Myriad Pools")
            val bears = human.battlefield.card("Grizzly Bears")
            val iid = human.battlefield.iid(bears)
            val original = accumulator.objects.getValue(iid).grpId
            val copied = accumulator.objects.getValue(human.hand.iid("Gingerbrute")).grpId
            check(activateMana("The Myriad Pools", selectedColor = ManaColor.Blue_afc9))
            check(castSpellByName("Gingerbrute"))
            check(passUntil { allMessages.lastOrNull()?.hasSelectTargetsReq() == true })
            selectTargets(listOf(iid))
            check(activateAbility("Wasteland"))
            selectTargets(listOf(pools))
            check(passUntil { human.getZone(ZoneType.Graveyard).cards.any { it.name == "The Everflowing Well" } })
            bears.isCloned shouldBe false
            check(passUntil { bears.isCloned })
            bears.name shouldBe "Gingerbrute"
            for (states in listOf(allMessages.gameStateMessages(), guestStates())) {
                assertTriggeredCopy(states, iid, original, copied, pools)
            }
        }
    })

private const val ENTRY_AFFECTOR = -3 // uint32 system value 4294967293
private val guestSeat = SeatId(2)

private fun MatchFlowHarness.watchOtherSeat() = bridge.cutCoordinator.registerViewer(guestSeat)

private fun MatchFlowHarness.guestStates(): List<GameStateMessage> =
    bridge.cutCoordinator
        .drain(guestSeat)
        .flatten()
        .gameStateMessages()

private fun MatchFlowHarness.bounce(iid: Int) {
    check(castSpellByName("Unsummon"))
    selectTargets(listOf(iid))
    passUntilResolved()
}

private fun GameStateMessage.copyRows(iid: Int) =
    persistentAnnotationsList.filter { AnnotationType.CopiedObject in it.typeList && it.affectedIdsList == listOf(iid) }

private fun AnnotationInfo.introduces(row: AnnotationInfo) =
    AnnotationType.LayeredEffectCreated in typeList && affectedIdsList == listOf(row.detailInt(DetailKeys.EFFECT_ID))

private fun List<GameStateMessage>.firstBattlefieldState(iid: Int) =
    first { state -> state.gameObjectsList.any { it.instanceId == iid && it.zoneId == ZoneIds.BATTLEFIELD } }

private fun assertTriggeredCopy(
    states: List<GameStateMessage>,
    iid: Int,
    original: Int,
    copied: Int,
    source: Int,
): AnnotationInfo {
    val birth = states.singleOrNull { it.copyRows(iid).isNotEmpty() } ?: error("Expected one CopiedObject birth for $iid")
    val resolution = birth.annotationsList.single { AnnotationType.ResolutionComplete in it.typeList }
    val trigger =
        states
            .flatMap { it.gameObjectsList }
            .first { it.type == GameObjectType.Ability && it.instanceId == resolution.affectorId }
    trigger.parentId shouldBe source
    trigger.grpId shouldBeGreaterThan 0
    // protocol: CopiedObject.trigger-affector, CopiedObject.trigger-ability, CopiedObject.trigger-creation-affector
    val row = birth.assertCopy(iid, original, copied, source, trigger.grpId, trigger.instanceId)
    val creation = birth.annotationsList.single { it.introduces(row) }
    birth.annotationsList.indexOf(creation) shouldBeLessThan birth.annotationsList.indexOf(resolution)
    return row
}

// protocol: CopiedObject.layered, CopiedObject.overlay
private fun GameStateMessage.assertCopy(
    iid: Int,
    original: Int,
    copied: Int,
    source: Int,
    ability: Int?,
    creationSource: Int,
): AnnotationInfo {
    val row = copyRows(iid).single()
    val permanent = gameObjectsList.single { it.instanceId == iid }
    assertSoftly {
        row.typeList shouldContain AnnotationType.LayeredEffect
        row.affectorId shouldBe source
        row.detailInt(DetailKeys.COPY_FROM_GRPID) shouldBe copied
        row.detailsList.single { it.key == DetailKeys.LAYERED_EFFECT_TYPE }.valueStringList shouldBe listOf("CopyObject")
        row.detailsList.singleOrNull { it.key == DetailKeys.SOURCE_ABILITY_GRPID }?.valueInt32List shouldBe ability?.let(::listOf)
        row.detailsList.map { it.key } shouldNotContain "Duration"
        annotationsList.single { it.introduces(row) }.affectorId shouldBe creationSource
        permanent.grpId shouldBe original
        permanent.overlayGrpId shouldBe copied
    }
    return row
}

// protocol: CopiedObject.ends-with-destroyed
private fun assertRetired(
    states: List<GameStateMessage>,
    row: AnnotationInfo,
): GameStateMessage {
    val deletion = states.single { row.id in it.diffDeletedPersistentAnnotationIdsList }
    deletion.annotationsList
        .filter { AnnotationType.LayeredEffectDestroyed in it.typeList }
        .flatMap { it.affectedIdsList } shouldContain row.detailInt(DetailKeys.EFFECT_ID)
    return deletion
}

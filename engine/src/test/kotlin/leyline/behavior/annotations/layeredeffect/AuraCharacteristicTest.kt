package leyline.behavior.annotations.layeredeffect

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CardColor
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.SubType

class AuraCharacteristicTest :
    SessionTest({
        // protocol: ModifiedName.aura-title, ModifiedName.aura-row, ModifiedPower.aura-base-stats, ModifiedType.aura-plain
        // protocol: RemoveAbility.aura-retirement-source
        session(
            "Witness Protection publishes five effects without replacing the card's printing or retiring its unrelated pump",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Elegy Acolyte;Island;Island;Plains;Plains;Forest
                humanhand=Witness Protection;Giant Growth;Revoke Existence;Unsummon
                humanlibrary=Island;Island
                ailibrary=Island;Island
                """.trimIndent(),
            fullControl = true,
        ) {
            val target = human.battlefield.iid(ACOLYTE)
            val printed = accumulator.objects.getValue(target)
            printed.uniqueAbilitiesCount shouldBeGreaterThan 0
            val birth =
                castAt("Witness Protection", target).single { gsm ->
                    gsm.gameObjectsList.any { it.instanceId == target && it.subtypesList == listOf(SubType.Citizen) }
                }
            val aura = human.battlefield.iid("Witness Protection")
            val rows = birth.layeredRows(target)
            val modified = accumulator.objects.getValue(target)
            assertSoftly {
                modified.name shouldBe 567965 // Legitimate Businessperson
                modified.grpId shouldBe printed.grpId
                modified.overlayGrpId shouldBe printed.overlayGrpId
                modified.cardTypesList shouldBe listOf(CardType.Creature)
                modified.subtypesList shouldBe listOf(SubType.Citizen)
                modified.colorList shouldBe listOf(CardColor.White_a3b0, CardColor.Green_a3b0)
                modified.power.value shouldBe 1
                modified.toughness.value shouldBe 1
                modified.uniqueAbilitiesList shouldBe emptyList()
                rows.map { it.typeList.toSet() }.toSet() shouldBe witnessLayers
                rows.size shouldBe witnessLayers.size
                birth.assertIntroduced(rows, aura)
                rows.single { AnnotationType.ModifiedType in it.typeList }.detailsList.map { it.key } shouldBe listOf(DetailKeys.EFFECT_ID)
                rows.single { AnnotationType.ModifiedColor in it.typeList }.assertSetColors(CardColor.Green_a3b0, CardColor.White_a3b0)
                rows
                    .single { AnnotationType.RemoveAbility in it.typeList }
                    .detailsList
                    .single { it.key == target.toString() }
                    .valueStringList shouldBe listOf("all")
            }

            val pump =
                castAt("Giant Growth", target)
                    .flatMap { it.layeredRows(target) }
                    .distinctBy { it.id }
                    .single { it.effectId() !in rows.map(AnnotationInfo::effectId) }
            accumulator.objects
                .getValue(target)
                .power.value shouldBe 4
            val restore =
                castAt("Revoke Existence", aura).single { gsm ->
                    gsm.gameObjectsList.any { it.instanceId == target && it.name == printed.name }
                }
            val restored = accumulator.objects.getValue(target)
            assertSoftly {
                restored.grpId shouldBe printed.grpId
                restored.cardTypesList shouldBe printed.cardTypesList
                restored.subtypesList shouldBe printed.subtypesList
                restored.colorList shouldBe printed.colorList
                restored.uniqueAbilitiesList.map { it.grpId } shouldBe printed.uniqueAbilitiesList.map { it.grpId }
                restored.power.value shouldBe 7
                restored.toughness.value shouldBe 7
                restore.assertRetired(rows)
                restore.assertDestroyedBy(rows, aura)
                (pump.id in restore.diffDeletedPersistentAnnotationIdsList) shouldBe false
                (pump.effectId() in restore.destroyedEffects()) shouldBe false
            }
            val leave = castAt("Unsummon", target)
            human.hand.iid(ACOLYTE) shouldBe
                leave
                    .flatMap { it.annotationsList }
                    .single { AnnotationType.ObjectIdChanged in it.typeList && it.detailInt(DetailKeys.ORIG_ID) == target }
                    .detailInt(DetailKeys.NEW_ID)
            leave.single { pump.id in it.diffDeletedPersistentAnnotationIdsList }.assertRetired(listOf(pump))
        }

        // protocol: ModifiedType.aura-plain, ModifiedColor.aura-set, ModifiedColor.aura-colors
        session(
            "Imprisoned in the Moon publishes separate colorless and land effects that retire when the recipient leaves",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Elegy Acolyte;Island;Island;Island;Island;Island
                humanhand=Imprisoned in the Moon;Boomerang
                humanlibrary=Island;Island
                ailibrary=Island;Island
                """.trimIndent(),
            fullControl = true,
        ) {
            val target = human.battlefield.iid(ACOLYTE)
            val printed = accumulator.objects.getValue(target)
            val birth =
                castAt("Imprisoned in the Moon", target).single { gsm ->
                    gsm.gameObjectsList.any { it.instanceId == target && it.cardTypesList == listOf(CardType.Land_a80b) }
                }
            val modified = accumulator.objects.getValue(target)
            val aura = human.battlefield.iid("Imprisoned in the Moon")
            val layers = birth.layeredRows(target)
            val rows =
                layers.filter {
                    AnnotationType.ModifiedColor in it.typeList || AnnotationType.ModifiedType in it.typeList
                }
            assertSoftly {
                modified.name shouldBe printed.name
                modified.grpId shouldBe printed.grpId
                modified.cardTypesList shouldBe listOf(CardType.Land_a80b)
                modified.subtypesList shouldBe emptyList()
                modified.colorList shouldBe emptyList()
                rows.map { it.typeList.toSet() }.toSet() shouldBe
                    setOf(layerTypes(AnnotationType.ModifiedColor), layerTypes(AnnotationType.ModifiedType))
                rows.size shouldBe 2
                birth.assertIntroduced(rows, aura)
                layers.map(AnnotationInfo::effectId).toSet().size shouldBe layers.size
                rows.single { AnnotationType.ModifiedType in it.typeList }.detailsList.map { it.key } shouldBe listOf(DetailKeys.EFFECT_ID)
                rows.single { AnnotationType.ModifiedColor in it.typeList }.assertSetColors(CardColor.Colorless_a3b0)
            }
            val leave =
                castAt("Boomerang", target).single { gsm ->
                    gsm.annotationsList.any { AnnotationType.ObjectIdChanged in it.typeList && it.detailInt(DetailKeys.ORIG_ID) == target }
                }
            leave.assertRetired(rows)
            leave.assertDestroyedBy(rows, aura)
        }

        session(
            "overlapping Aura color and type effects retain independent source identities",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Elegy Acolyte;Island;Island;Island;Plains;Plains
                humanhand=Witness Protection;Frogify;Revoke Existence
                humanlibrary=Island;Island
                ailibrary=Island;Island
                """.trimIndent(),
            fullControl = true,
        ) {
            val target = human.battlefield.iid(ACOLYTE)
            val witnessRows = castAt("Witness Protection", target).flatMap { it.layeredRows(target) }.distinctBy { it.id }
            val witness = human.battlefield.iid("Witness Protection")
            witnessRows.size shouldBe witnessLayers.size
            val frogifyRows = castAt("Frogify", target).flatMap { it.layeredRows(target) }.distinctBy { it.id }
            val frogify = human.battlefield.iid("Frogify")
            assertSoftly {
                frogifyRows.map { it.affectorId }.toSet() shouldBe setOf(frogify)
                frogifyRows
                    .single { AnnotationType.ModifiedColor in it.typeList }
                    .assertSetColors(CardColor.Blue_a3b0)
                (frogifyRows.map(AnnotationInfo::effectId).toSet() intersect witnessRows.map(AnnotationInfo::effectId).toSet()) shouldBe
                    emptySet()
                accumulator.objects.getValue(target).colorList shouldBe listOf(CardColor.Blue_a3b0)
            }

            val restore =
                castAt("Revoke Existence", frogify).single { gsm ->
                    gsm.gameObjectsList.any { it.instanceId == target && it.subtypesList == listOf(SubType.Citizen) }
                }
            assertSoftly {
                restore.assertRetired(frogifyRows)
                restore.assertDestroyedBy(frogifyRows, frogify)
                (restore.diffDeletedPersistentAnnotationIdsList intersect witnessRows.map { it.id }.toSet()) shouldBe emptySet()
                (restore.destroyedEffects() intersect witnessRows.map(AnnotationInfo::effectId).toSet()) shouldBe emptySet()
                accumulator.objects.getValue(target).colorList shouldBe listOf(CardColor.White_a3b0, CardColor.Green_a3b0)
            }
            val reconnect = allMessages.size
            reconnectLocalSeat()
            val published = allMessages.drop(reconnect).gameStateMessages().first { it.layeredRows(target).isNotEmpty() }
            published.layeredRows(target).toSet() shouldBe witnessRows.toSet()
            published.layeredRows(target).map { it.affectorId }.toSet() shouldBe setOf(witness)
        }
    })

private const val ACOLYTE = "Elegy Acolyte"

private val witnessLayers =
    setOf(
        layerTypes(AnnotationType.ModifiedName),
        layerTypes(AnnotationType.ModifiedColor),
        layerTypes(AnnotationType.ModifiedType),
        layerTypes(AnnotationType.RemoveAbility),
        layerTypes(AnnotationType.ModifiedPower, AnnotationType.ModifiedToughness),
    )

private fun layerTypes(vararg types: AnnotationType): Set<AnnotationType> = types.toSet() + AnnotationType.LayeredEffect

private fun MatchFlowHarness.castAt(
    spell: String,
    target: Int,
): List<GameStateMessage> {
    val before = allMessages.size
    castSpellByName(spell) shouldBe true
    selectTargets(listOf(target))
    passUntilResolved()
    return allMessages.drop(before).gameStateMessages()
}

private fun GameStateMessage.layeredRows(target: Int): List<AnnotationInfo> =
    persistentAnnotationsList.filter { AnnotationType.LayeredEffect in it.typeList && it.affectedIdsList == listOf(target) }

private fun AnnotationInfo.effectId(): Int = detailInt(DetailKeys.EFFECT_ID)

private fun AnnotationInfo.assertSetColors(vararg colors: CardColor) {
    detailsList.single { it.key == DetailKeys.COLOR }.valueInt32List shouldBe colors.map { it.number }
    detailsList.single { it.key == DetailKeys.MODIFICATION_TYPE }.valueStringList shouldBe listOf("Set")
}

private fun GameStateMessage.assertIntroduced(
    rows: List<AnnotationInfo>,
    source: Int,
) {
    rows.map(AnnotationInfo::effectId).toSet().size shouldBe rows.size
    for (row in rows) {
        row.affectorId shouldBe source
        annotationsList
            .single { AnnotationType.LayeredEffectCreated in it.typeList && it.affectedIdsList == listOf(row.effectId()) }
            .affectorId shouldBe source
    }
}

private fun GameStateMessage.assertRetired(rows: List<AnnotationInfo>) {
    val destroyed = destroyedEffects()
    for (row in rows) {
        diffDeletedPersistentAnnotationIdsList shouldContain row.id
        destroyed shouldContain row.effectId()
    }
}

private fun GameStateMessage.assertDestroyedBy(
    rows: List<AnnotationInfo>,
    source: Int,
) {
    annotationsList
        .filter { AnnotationType.LayeredEffectDestroyed in it.typeList && it.affectorId == source }
        .flatMap { it.affectedIdsList }
        .intersect(rows.map(AnnotationInfo::effectId).toSet()) shouldBe rows.map(AnnotationInfo::effectId).toSet()
}

private fun GameStateMessage.destroyedEffects(): List<Int> =
    annotationsList
        .filter { AnnotationType.LayeredEffectDestroyed in it.typeList }
        .flatMap { it.affectedIdsList }

package leyline.mechanics.paradigm

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.mapping.ZoneIds
import leyline.testkit.FixturePinned
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.detailString
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

private const val PARADIGM_COPY_TRIGGER = 205572
private const val FREE_CAST = 149
private const val GERMINATION_PRACTICUM = 102608
private const val DECORUM_DISSERTATION = 102537
private const val DECORUM_TARGETING = 2135

private val GERMINATION_PUZZLE =
    """
    [metadata]
    Name:Paradigm - Germination Practicum
    Goal:Resolve a Paradigm spell, then cast its recurring copy.
    Turns:6

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Germination Practicum
    humanbattlefield=Forest;Forest;Forest;Forest;Forest;Grizzly Bears
    humanlibrary=Forest;Forest;Forest;Forest;Forest
    ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
    """.trimIndent()

private val DECORUM_PUZZLE =
    """
    [metadata]
    Name:Paradigm - Decorum Dissertation
    Goal:Copy a targeted Paradigm spell and target a player.
    Turns:6

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Decorum Dissertation
    humanbattlefield=Swamp;Swamp;Swamp;Swamp;Swamp
    humanlibrary=Swamp;Swamp;Swamp;Swamp;Swamp
    ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
    """.trimIndent()

@FixturePinned
class ParadigmLifecycleTest :
    SessionTest({
        session(
            "untargeted Paradigm original self-exiles, creates Main1 trigger, and casts copy for free",
            puzzle = GERMINATION_PUZZLE,
        ) {
            resolveSpell("Germination Practicum").shouldBeTrue()
            human
                .getZone(ZoneType.Exile)
                .cards
                .any { it.name == "Germination Practicum" }
                .shouldBeTrue()
            val pendingHolder =
                gsms()
                    .flatMap { it.gameObjectsList }
                    .firstOrNull {
                        it.type == GameObjectType.TriggerHolder &&
                            it.objectSourceGrpId == GERMINATION_PRACTICUM &&
                            it.uniqueAbilitiesList.any { ability -> ability.grpId == PARADIGM_COPY_TRIGGER }
                    }
            pendingHolder shouldNotBe null

            val sawFreeCopyCast =
                passUntil(maxPasses = 30) {
                    gsms().flatMap { it.annotationsList }.any { it.isParadigmCopyCastAction() }
                }
            sawFreeCopyCast.shouldBeTrue()
            val sawCopySelfExile =
                passUntil(maxPasses = 30) {
                    gsms()
                        .flatMap { it.annotationsList }
                        .count { it.isStackToExileParadigmTransfer() }
                        .let { it >= 2 }
                }
            sawCopySelfExile.shouldBeTrue()

            val allGsms = gsms()
            val allAnnotations = allGsms.flatMap { it.annotationsList }
            val originalStackToExile = allAnnotations.first { it.isStackToExileParadigmTransfer() }
            val originalExileIid = originalStackToExile.affectedIdsList.single()
            val originalStackIid =
                allAnnotations
                    .first { it.isObjectIdChangedTo(originalExileIid) }
                    .detailInt("orig_id")
            val copyCastAction = allAnnotations.first { it.isParadigmCopyCastAction() }
            val copyStackIid = copyCastAction.affectedIdsList.single()
            val copyTransfer = allAnnotations.first { it.isExileToStackParadigmCastTransfer(copyStackIid) }
            val triggerIid = copyTransfer.affectorId
            // protocol: Paradigm.holder-persists, Paradigm.copy-transfer, Paradigm.copy-accepted
            assertSoftly {
                // One self-exile each for the original and the copy.
                allAnnotations.count { it.isStackToExileParadigmTransfer() } shouldBe 2

                pendingHolder?.parentId shouldBe originalStackIid
                allGsms.none { pendingHolder?.instanceId in it.diffDeletedInstanceIdsList }.shouldBeTrue()

                triggerIid shouldNotBe 0
                allAnnotations.firstOrNull { it.isParadigmCopyCastAction() } shouldNotBe null
                copyTransfer.affectorId shouldBe triggerIid
                allAnnotations
                    .firstOrNull { it.isObjectIdChangedTo(copyStackIid) }
                    ?.let { objectIdChanged ->
                        objectIdChanged.affectorId shouldBe triggerIid
                        objectIdChanged.detailInt("orig_id") shouldNotBe copyStackIid
                    } shouldNotBe null
                // protocol: ObjectIdChanged.orig-not-ended
                val copyExileIid = allAnnotations.filter { it.isStackToExileParadigmTransfer() }[1].affectedIdsList.single()
                allAnnotations.first { it.isObjectIdChangedTo(copyExileIid) }.detailInt("orig_id") shouldBe copyStackIid
                allMessages.none { it.hasOptionalActionMessage() }.shouldBeTrue()

                // protocol: Paradigm.copy-created
                // The copy shows in exile, as a child of the resolving trigger, in a state before the cast.
                val copyExileId = allAnnotations.first { it.isObjectIdChangedTo(copyStackIid) }.detailInt("orig_id")
                val castGsm = allGsms.first { gsm -> gsm.annotationsList.any { it.isObjectIdChangedTo(copyStackIid) } }
                val shownCopy =
                    allGsms
                        .filter { it.gameStateId < castGsm.gameStateId }
                        .flatMap { it.gameObjectsList }
                        .lastOrNull { it.instanceId == copyExileId }
                shownCopy?.zoneId shouldBe ZoneIds.EXILE
                shownCopy?.parentId shouldBe triggerIid
                shownCopy?.isCopy shouldBe true
                castGsm.gameObjectsList.first { it.instanceId == copyStackIid }.parentId shouldBe 0
                castGsm.annotationsList.count {
                    it.typeList.contains(AnnotationType.ZoneTransfer_af5a) && copyStackIid in it.affectedIdsList
                } shouldBe 1
            }
        }

        session(
            "targeted Paradigm copy prompt uses copied card source and targeting metadata",
            puzzle = DECORUM_PUZZLE,
        ) {
            castSpellByName("Decorum Dissertation").shouldBeTrue()
            val originalTargetSourceId = allMessages.last { it.hasSelectTargetsReq() }.selectTargetsReq.sourceId
            selectTargets(listOf(OPPONENT_SEAT))
            passUntilResolved()
            human
                .getZone(ZoneType.Exile)
                .cards
                .any { it.name == "Decorum Dissertation" }
                .shouldBeTrue()

            val sawCopyTargetPrompt =
                passUntil(maxPasses = 30) {
                    allMessages.any { it.hasSelectTargetsReq() && it.selectTargetsReq.sourceId != originalTargetSourceId }
                }
            sawCopyTargetPrompt.shouldBeTrue()

            val copyTargetMessage = allMessages.last { it.hasSelectTargetsReq() && it.selectTargetsReq.sourceId != originalTargetSourceId }
            val copyTargetReq = copyTargetMessage.selectTargetsReq
            val copyTargetGsm =
                gsms().first { gsm ->
                    gsm.gameStateId == copyTargetMessage.gameStateId &&
                        gsm.gameObjectsList.any {
                            it.type == GameObjectType.Ability && it.grpId == PARADIGM_COPY_TRIGGER
                        }
                }
            assertSoftly {
                copyTargetReq.sourceId shouldNotBe 0
                copyTargetReq.abilityGrpId shouldBe DECORUM_DISSERTATION
                gsms()
                    .flatMap { it.annotationsList }
                    .none {
                        it.isObjectIdChangedTo(copyTargetReq.sourceId) &&
                            it.detailInt("orig_id") == copyTargetReq.sourceId
                    }.shouldBeTrue()
                val triggerIid =
                    copyTargetGsm.gameObjectsList
                        .first {
                            it.type == GameObjectType.Ability && it.grpId == PARADIGM_COPY_TRIGGER
                        }.instanceId
                gsms()
                    .flatMap { it.annotationsList }
                    .first { it.isExileToStackParadigmCastTransfer(copyTargetReq.sourceId) }
                    .affectorId shouldBe triggerIid
                // protocol: Paradigm.copy-created
                val castAnnotations = gsms().first { it.gameStateId == copyTargetMessage.gameStateId }.annotationsList
                castAnnotations.count {
                    it.typeList.contains(AnnotationType.ZoneTransfer_af5a) &&
                        copyTargetReq.sourceId in it.affectedIdsList
                } shouldBe
                    1
                val copyExileId = castAnnotations.first { it.isObjectIdChangedTo(copyTargetReq.sourceId) }.detailInt("orig_id")
                gsms()
                    .filter { it.gameStateId < copyTargetMessage.gameStateId }
                    .flatMap { it.gameObjectsList }
                    .any { it.instanceId == copyExileId && it.zoneId == ZoneIds.EXILE }
                    .shouldBeTrue()
                val copySourceObjects =
                    gsms()
                        .flatMap { it.gameObjectsList }
                        .filter { it.instanceId == copyTargetReq.sourceId }
                copySourceObjects
                    .firstOrNull {
                        it.instanceId == copyTargetReq.sourceId &&
                            it.type == GameObjectType.Card &&
                            it.grpId == DECORUM_DISSERTATION &&
                            it.zoneId == ZoneIds.STACK &&
                            it.isCopy
                    } shouldNotBe null
                val target = copyTargetReq.targetsList.first()
                target.prompt.parametersList
                    .first { it.parameterName == "CardId" }
                    .numberValue shouldBe copyTargetReq.sourceId
                target.targetingAbilityGrpId shouldBe DECORUM_TARGETING
                gsms()
                    .flatMap { it.persistentAnnotationsList }
                    .firstOrNull {
                        it.typeList.contains(AnnotationType.CastingTimeOption) &&
                            it.affectedIdsList.contains(copyTargetReq.sourceId) &&
                            it.detailInt("type") == 13 &&
                            it.detailInt("alternateCostGrpId") == FREE_CAST &&
                            it.detailInt("castAbilityGrpId") == PARADIGM_COPY_TRIGGER
                    } shouldNotBe null
            }

            selectTargets(listOf(OPPONENT_SEAT))
            passUntilResolved()
            val sawCopySelfExile =
                passUntil(maxPasses = 30) {
                    gsms()
                        .flatMap { it.annotationsList }
                        .count { it.isStackToExileParadigmTransfer() }
                        .let { it >= 2 }
                }

            assertSoftly {
                sawCopySelfExile.shouldBeTrue()
                gsms()
                    .flatMap { it.annotationsList }
                    .firstOrNull { it.isParadigmCopyCastAction() } shouldNotBe null
                gsms()
                    .flatMap { it.annotationsList }
                    .count { it.isStackToExileParadigmTransfer() } shouldBe 2
                allMessages.none { it.hasOptionalActionMessage() }.shouldBeTrue()
            }
        }

        session(
            "an AI's Paradigm copy shows in exile before its cast",
            puzzle =
                """
                [metadata]
                Name:Paradigm - AI Germination Practicum
                Goal:The AI resolves a Paradigm spell, then casts its recurring copy.
                Turns:8

                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                aihand=Germination Practicum
                aibattlefield=Forest;Forest;Forest;Forest;Forest;Grizzly Bears
                ailibrary=Forest;Forest;Forest;Forest;Forest;Forest;Forest
                humanlibrary=Island;Island;Island;Island;Island;Island;Island
                """.trimIndent(),
        ) {
            fun copyCast() =
                gsms().flatMap { it.annotationsList }.firstOrNull { cast ->
                    cast.typeList.contains(AnnotationType.ZoneTransfer_af5a) &&
                        cast.detailInt("zone_src") == ZoneIds.EXILE &&
                        cast.detailInt("zone_dest") == ZoneIds.STACK &&
                        cast.detailString("category") == "CastSpell"
                }
            passUntil(maxPasses = 80) { copyCast() != null }.shouldBeTrue()
            val copyStackIid = copyCast()!!.affectedIdsList.single()
            // protocol: Paradigm.copy-created
            val castGsm = gsms().first { gsm -> gsm.annotationsList.any { it.isObjectIdChangedTo(copyStackIid) } }
            val copyExileId = castGsm.annotationsList.first { it.isObjectIdChangedTo(copyStackIid) }.detailInt("orig_id")
            val shownCopy =
                gsms()
                    .filter { it.gameStateId < castGsm.gameStateId }
                    .flatMap { it.gameObjectsList }
                    .lastOrNull { it.instanceId == copyExileId }
            assertSoftly {
                shownCopy?.zoneId shouldBe ZoneIds.EXILE
                shownCopy?.isCopy shouldBe true
            }
        }
    })

private fun List<GREToClientMessage>.gsms(): List<GameStateMessage> =
    mapNotNull { if (it.hasGameStateMessage()) it.gameStateMessage else null }

private fun MatchFlowHarness.gsms(): List<GameStateMessage> = allMessages.gsms()

private fun AnnotationInfo.isStackToExileParadigmTransfer(): Boolean =
    typeList.contains(AnnotationType.ZoneTransfer_af5a) &&
        detailInt("zone_src") == ZoneIds.STACK &&
        detailInt("zone_dest") == ZoneIds.EXILE &&
        detailString("category") == "Exile"

private fun AnnotationInfo.isExileToStackParadigmCastTransfer(stackIid: Int): Boolean =
    typeList.contains(AnnotationType.ZoneTransfer_af5a) &&
        affectedIdsList.contains(stackIid) &&
        detailInt("zone_src") == ZoneIds.EXILE &&
        detailInt("zone_dest") == ZoneIds.STACK &&
        detailString("category") == "CastSpell"

private fun AnnotationInfo.isObjectIdChangedTo(newIid: Int): Boolean =
    typeList.contains(AnnotationType.ObjectIdChanged) && detailInt("new_id") == newIid

private fun AnnotationInfo.isParadigmCopyCastAction(): Boolean =
    typeList.contains(AnnotationType.UserActionTaken) &&
        detailIntOrNull("actionType") == ActionType.Cast.number &&
        detailIntOrNull("alternativeGrpId") == FREE_CAST &&
        detailIntOrNull("abilityGrpId") == PARADIGM_COPY_TRIGGER

private fun AnnotationInfo.detailIntOrNull(key: String): Int? =
    detailsList.firstOrNull { it.key == key }?.takeIf { it.valueInt32Count > 0 }?.getValueInt32(0)

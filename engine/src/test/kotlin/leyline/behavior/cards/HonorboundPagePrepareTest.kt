package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.annotations.AnnotationConstants
import leyline.game.codes.DetailKeys
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.firstGameObjectByIid
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

private val EMERITUS_PREPARED_EMPTY_GRAVEYARD_PUZZLE =
    """
    [metadata]
    Name:Emeritus Prepared Empty Graveyard
    Goal:Win
    Turns:3
    Difficulty:Easy
    Description:Cast Emeritus of Abundance with no card available for its prepared spell.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Emeritus of Abundance
    humanbattlefield=Forest;Forest;Forest
    humanlibrary=Forest;Forest;Forest
    ailibrary=Mountain;Mountain;Mountain
    """.trimIndent()

private val TWO_PREPARED_PUZZLE =
    """
    [metadata]
    Name:Two Prepared Creatures
    Goal:Win
    Turns:3
    Difficulty:Easy
    Description:Two different prepared creatures simultaneously — each owns its own exile copy with its own parentId.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=8

    humanhand=Honorbound Page;Elite Interceptor
    humanbattlefield=Plains;Plains;Plains;Plains;Plains;Plains
    humanlibrary=Plains;Plains;Plains;Plains
    aibattlefield=Grizzly Bears
    ailibrary=Forest;Forest;Forest;Forest
    """.trimIndent()

private val SHARED_PREPARE_SPELL_PUZZLE =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Prudent Fateseer;Fatehold Chronologist
    humanbattlefield=Island;Island;Island;Island;Island;Island;Island;Island;Island;Island;Island;Island
    humanlibrary=Island;Island;Island;Island;Island;Island
    ailibrary=Mountain;Mountain;Mountain
    """.trimIndent()

private val PREPARED_LOSER_PUZZLE =
    """
    [metadata]
    Name:Prepared Creature Through A Loss
    Goal:Win
    Turns:5
    Difficulty:Easy
    Description:Cast Honorbound Page with an empty library, then lose by drawing from it.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Honorbound Page
    humanbattlefield=Plains;Plains;Plains;Plains;Plains
    ailibrary=Forest;Forest;Forest;Forest
    """.trimIndent()

/**
 * Active Prepared `Designation` pAnns (DesignationType=24) emitted in the
 * slice, deduped by id. Persistent annotations are differential — a pAnn
 * added in an earlier diff GSM doesn't republish in later ones, so a single
 * GSM lookup misses them.
 */
private fun List<GREToClientMessage>.preparedDesignations(): List<AnnotationInfo> =
    persistentAnnotationsOfType(AnnotationType.Designation)
        .filter { ann ->
            ann.detailsList.any {
                it.key == DetailKeys.DESIGNATION_TYPE &&
                    it.valueInt32Count > 0 &&
                    it.getValueInt32(0) == AnnotationConstants.DESIGNATION_TYPE_PREPARED
            }
        }.distinctBy { it.id }

/**
 * End-to-end coverage for the Prepared card-state designation.
 *
 * Honorbound Page enters prepared via an ETB replacement effect. Forge's
 * AlterAttributeEffect spawns a copy of the alternate face (Forum's Favor)
 * into Exile, parented to a command-zone effect that holds a MayPlay static.
 *
 * Contract validated here:
 *
 * - Persistent `Designation` annotation with type 24 (Prepared), anchored on
 *   the live battlefield creature, carrying `PreparedCopyZcid` pointing at
 *   the exile copy.
 * - Exile copy projects as `GameObjectType_Card` (not Token) with
 *   `isCopy=true`, `parentId` pointing back at the prepared creature, and
 *   `grpId` resolved to the prepare-spell face linked to that creature, with
 *   name lookup only as a fallback.
 * - Cast-from-exile is offered as a normal `Cast` action and resolves through
 *   `GrpIdResolver.resolve` without tripping the strict-mode token-grpId
 *   guard — Forge reallocates the copy's `Card.id` on the exile→stack
 *   transition, so detection has to be state-based, not identity-based.
 */
class HonorboundPagePrepareTest :
    SessionTest({

        session(
            "a player who loses keeps their prepared creature and its prepared state through game over",
            puzzle = PREPARED_LOSER_PUZZLE,
        ) {
            castSpellByName("Honorbound Page")
            passUntilResolved()
            val sourceIid = human.battlefield.iid("Honorbound Page")
            val copyIid = human.exile.iid("Forum's Favor")

            passUntil(maxPasses = 40) { false }
            isGameOver().shouldBeTrue()

            val deleted = allMessages.filter { it.hasGameStateMessage() }.flatMap { it.gameStateMessage.diffDeletedInstanceIdsList }
            assertSoftly {
                deleted shouldNotContain sourceIid
                accumulator.objects.getValue(sourceIid).zoneId shouldBe ZoneIds.BATTLEFIELD
                deleted shouldNotContain copyIid
                accumulator.objects.getValue(copyIid).zoneId shouldBe ZoneIds.EXILE
                accumulator.objects.getValue(copyIid).parentId shouldBe sourceIid
            }
        }

        session(
            "Prepared state: persistent Designation + exile copy projection",
            puzzleFile = "data/puzzles/honorbound-page-prepare.pzl",
        ) {
            castSpellByName("Honorbound Page")
            passUntilResolved()

            val sourceIid = human.battlefield.iid("Honorbound Page")
            val copyIid = human.exile.iid("Forum's Favor")

            // Persistent annotations are differential — pAnns added in earlier
            // GSMs aren't republished in later diffs. Walk every emitted GSM,
            // dedupe by id, take the matching Prepared Designation.
            val designation = allMessages.preparedDesignations().single()
            assertSoftly {
                designation.affectorId shouldBe sourceIid
                designation.affectedIdsList shouldContain sourceIid
                designation
                    .detailsList
                    .first { it.key == DetailKeys.PREPARED_COPY_ZCID }
                    .getValueInt32(0) shouldBe copyIid
            }

            // Exile copy GameObjectInfo: rendered as Card (not Token), parented back
            // to the source creature, isCopy=true, grpId resolved to the
            // creature's own prepare-spell face — bypasses the engine-spawned-token grpId path.
            val copyObj = allMessages.firstGameObjectByIid(copyIid)
            copyObj.shouldNotBeNull()
            assertSoftly {
                copyObj.type shouldBe GameObjectType.Card
                copyObj.isCopy shouldBe true
                // protocol: Prepared.copy-parent
                copyObj.parentId shouldBe sourceIid
                copyObj.grpId shouldNotBe 0
                copyObj.zoneId shouldBe ZoneIds.EXILE
                // Prepared copies do NOT carry objectSourceGrpId — that field is
                // reserved for engine-spawned tokens (e.g. Krenko goblins).
                copyObj.objectSourceGrpId shouldBe 0
            }
        }

        session(
            "a prepare spell shared by several creatures keeps its own creature's face in exile and on the stack",
            puzzle = SHARED_PREPARE_SPELL_PUZZLE,
        ) {
            val repo = bridge.cardRepository

            fun face(creature: String): Int = repo.findLinkedFaceByName(repo.findGrpIdByName(creature)!!, "Peer Review")!!

            face("Prudent Fateseer") shouldNotBe face("Fatehold Chronologist")
            listOf("Prudent Fateseer", "Fatehold Chronologist").forEach { creature ->
                castSpellByName(creature).shouldBeTrue()
                passUntilResolved()
                val copy = accumulator.objects.values.single { it.parentId == human.battlefield.iid(creature) }
                assertSoftly {
                    copy.zoneId shouldBe ZoneIds.EXILE
                    // protocol: Prepared.copy-parent
                    copy.grpId shouldBe face(creature)
                }
            }

            castSpellByName("Peer Review", zone = ZoneType.Exile).shouldBeTrue()
            accumulator.objects.values
                .single { it.zoneId == ZoneIds.STACK }
                .grpId shouldBe face("Prudent Fateseer")
        }

        session(
            "Prepared spell with no legal mandatory target is inactive",
            puzzle = EMERITUS_PREPARED_EMPTY_GRAVEYARD_PUZZLE,
        ) {
            castSpellByName("Emeritus of Abundance")
            passUntilResolved()

            val copyIid = human.exile.iid("Regrowth")
            val actions =
                allMessages
                    .last { message ->
                        message.hasActionsAvailableReq() &&
                            message.actionsAvailableReq.inactiveActionsList.any { it.instanceId == copyIid }
                    }.actionsAvailableReq

            assertSoftly {
                actions.actionsList.count { it.actionType == ActionType.Cast && it.instanceId == copyIid } shouldBe 0
                actions.inactiveActionsList.count { it.actionType == ActionType.Cast && it.instanceId == copyIid } shouldBe 1
            }
        }

        session(
            "GrpIdResolver.resolve on prepared copy returns the creature's linked face, not 0",
            puzzleFile = "data/puzzles/honorbound-page-prepare.pzl",
        ) {
            castSpellByName("Honorbound Page")
            passUntilResolved()

            val copy =
                human.exile.card("Forum's Favor")
            val copyIid = human.exile.iid("Forum's Favor")
            val grpId = bridge.resolveGrpId(copy, copyIid)
            grpId shouldNotBe 0
            // One creature carries this spell, so the name finds the same face.
            grpId shouldBe bridge.cardRepository.findGrpIdByName("Forum's Favor")
        }

        session(
            "Cast-from-exile: action accepted and the stack copy resolves to a face",
            puzzleFile = "data/puzzles/honorbound-page-prepare.pzl",
        ) {
            castSpellByName("Honorbound Page")
            passUntilResolved()

            // Forge reallocates the exile copy's `Card.id` between the resolve that
            // creates it and the cast that puts it on the stack. State-based detection
            // resolves both forms as the creature's linked spell face, so the stack
            // form never reaches the strict token path.
            val cast = castSpellByName("Forum's Favor", zone = ZoneType.Exile)
            cast shouldBe true
            // Strict mode throws if the stack form resolves to 0.
        }

        session(
            "GainDesignation transient + Stack→Battlefield Resolve land in the same GSM",
            puzzleFile = "data/puzzles/honorbound-page-prepare.pzl",
        ) {
            castSpellByName("Honorbound Page")
            passUntilResolved()

            val sourceIid = human.battlefield.iid("Honorbound Page")

            // Find the GSM that carries the Stack→Battlefield Resolve ZoneTransfer
            // for Honorbound Page. The protocol spec requires GainDesignation type=24
            // anchored on the same creature in this same GSM.
            val resolveGsm =
                allMessages
                    .mapNotNull { if (it.hasGameStateMessage()) it.gameStateMessage else null }
                    .first { gsm ->
                        gsm.annotationsList.any { ann ->
                            ann.typeList.contains(AnnotationType.ZoneTransfer_af5a) &&
                                ann.affectedIdsList.contains(sourceIid) &&
                                ann.detailsList.any {
                                    it.key == DetailKeys.CATEGORY &&
                                        it.valueStringCount > 0 &&
                                        it.getValueString(0) == "Resolve"
                                } &&
                                ann.detailsList.any {
                                    it.key == DetailKeys.ZONE_DEST &&
                                        it.valueInt32Count > 0 &&
                                        it.getValueInt32(0) == ZoneIds.BATTLEFIELD
                                }
                        }
                    }

            val gainDesignation =
                resolveGsm.annotationsList.firstOrNull { ann ->
                    ann.typeList.contains(AnnotationType.GainDesignation) &&
                        ann.affectorId == sourceIid &&
                        ann.affectedIdsList.contains(sourceIid) &&
                        ann.detailsList.any {
                            it.key == DetailKeys.DESIGNATION_TYPE &&
                                it.valueInt32Count > 0 &&
                                it.getValueInt32(0) == AnnotationConstants.DESIGNATION_TYPE_PREPARED
                        }
                }
            gainDesignation shouldNotBe null
        }

        session(
            "LoseDesignation transient fires when the prepared copy is cast",
            puzzleFile = "data/puzzles/honorbound-page-prepare.pzl",
        ) {
            castSpellByName("Honorbound Page")
            passUntilResolved()

            val sourceIid = human.battlefield.iid("Honorbound Page")

            // Pre-cast: persistent Designation pAnn exists for the source. Save
            // its id so we can assert it's listed in diffDeletedPersistentAnnotationIds
            // after the cast clears the prepared state.
            val designationIdBeforeCast = allMessages.preparedDesignations().single().id
            val cutoffMessageCount = allMessages.size

            // Cast the prepared copy and select a target — Forge's SpellCast trigger
            // (Mode$ SpellCast | Static$ True | ValidSA$ Spell.IsRemembered) fires once
            // the cast completes on the stack, which only happens after target selection.
            // So the unprepare path runs only once we provide a target.
            castSpellByName("Forum's Favor", zone = ZoneType.Exile)

            // Guard against SessionTest defaults silently auto-resolving the
            // cast without a target selection step — if no SelectTargetsReq is
            // emitted between cast submission and target picking, the test would
            // pass vacuously without exercising the SpellCast trigger that fires
            // LoseDesignation. Assert the prompt actually surfaced.
            allMessages.drop(cutoffMessageCount).any { it.hasSelectTargetsReq() } shouldBe true

            val oppIid = ai.battlefield.iid("Grizzly Bears")
            selectTargets(listOf(oppIid))

            val postCastGsms =
                allMessages
                    .drop(cutoffMessageCount)
                    .mapNotNull { if (it.hasGameStateMessage()) it.gameStateMessage else null }
            val loseDesignation =
                postCastGsms
                    .flatMap { it.annotationsList }
                    .firstOrNull { ann ->
                        ann.typeList.contains(AnnotationType.LoseDesignation) &&
                            ann.affectorId == sourceIid &&
                            ann.detailsList.any {
                                it.key == DetailKeys.DESIGNATION_TYPE &&
                                    it.valueInt32Count > 0 &&
                                    it.getValueInt32(0) == AnnotationConstants.DESIGNATION_TYPE_PREPARED
                            }
                    }
            loseDesignation shouldNotBe null

            // The persistent Designation pAnn must also be torn down — its id should
            // appear in `diffDeletedPersistentAnnotationIds` on a post-cast GSM.
            val deletedIds =
                postCastGsms.flatMap { it.diffDeletedPersistentAnnotationIdsList }.toSet()
            deletedIds shouldContain designationIdBeforeCast
        }

        session(
            "Two prepared creatures: each Designation anchored on its own source iid",
            puzzle = TWO_PREPARED_PUZZLE,
        ) {
            castSpellByName("Honorbound Page")
            passUntilResolved()
            castSpellByName("Elite Interceptor")
            passUntilResolved()

            val honorbound = human.battlefield.iid("Honorbound Page")
            val interceptor = human.battlefield.iid("Elite Interceptor")
            val forumsFavor = human.exile.iid("Forum's Favor")
            val rejoinder = human.exile.iid("Rejoinder")

            // Persistent annotations are differential — pAnns added in earlier
            // GSMs aren't republished in later diffs. Walk every emitted GSM and
            // collect Prepared Designation pAnns by id; the most recent entry per
            // (affector, copy) pair is the source of truth.
            val allDesignations =
                allMessages
                    .mapNotNull { if (it.hasGameStateMessage()) it.gameStateMessage else null }
                    .flatMap { it.persistentAnnotationsList }
                    .filter { ann ->
                        ann.typeList.contains(AnnotationType.Designation) &&
                            ann.detailsList.any {
                                it.key == DetailKeys.DESIGNATION_TYPE &&
                                    it.valueInt32Count > 0 &&
                                    it.getValueInt32(0) == AnnotationConstants.DESIGNATION_TYPE_PREPARED
                            }
                    }.distinctBy { it.id }

            assertSoftly {
                allDesignations.size shouldBe 2
                val byAffector = allDesignations.associateBy { it.affectorId }
                byAffector
                    .getValue(honorbound)
                    .detailsList
                    .first { it.key == DetailKeys.PREPARED_COPY_ZCID }
                    .getValueInt32(0) shouldBe forumsFavor
                byAffector
                    .getValue(interceptor)
                    .detailsList
                    .first { it.key == DetailKeys.PREPARED_COPY_ZCID }
                    .getValueInt32(0) shouldBe rejoinder
            }

            // Each copy parented to its own source — read from the GSM that
            // introduced it (the resolve diff).
            val forumGsm =
                allMessages
                    .mapNotNull { if (it.hasGameStateMessage()) it.gameStateMessage else null }
                    .first { gsm -> gsm.gameObjectsList.any { it.instanceId == forumsFavor } }
            val rejoinderGsm =
                allMessages
                    .mapNotNull { if (it.hasGameStateMessage()) it.gameStateMessage else null }
                    .first { gsm -> gsm.gameObjectsList.any { it.instanceId == rejoinder } }
            val forumObj = forumGsm.gameObjectsList.first { it.instanceId == forumsFavor }
            val rejoinderObj = rejoinderGsm.gameObjectsList.first { it.instanceId == rejoinder }
            assertSoftly {
                forumObj.parentId shouldBe honorbound
                rejoinderObj.parentId shouldBe interceptor
                forumObj.type shouldBe GameObjectType.Card
                rejoinderObj.type shouldBe GameObjectType.Card
            }
        }

        session(
            "Exile copy uniqueAbilities reflect the spell face, not the source creature",
            puzzleFile = "data/puzzles/honorbound-page-prepare.pzl",
        ) {
            castSpellByName("Honorbound Page")
            passUntilResolved()

            // Find the latest GSM that carries the exile-copy gameObject —
            // the trailing post-content echo GSM has zero gameObjects, so
            // `last { hasGameStateMessage() }` would hit the empty echo and
            // fail to locate the projection.
            val copyIid = human.exile.iid("Forum's Favor")
            val gsm =
                allMessages
                    .last { it.hasGameStateMessage() && it.gameStateMessage.gameObjectsList.any { o -> o.instanceId == copyIid } }
                    .gameStateMessage
            val copyObj = gsm.gameObjectsList.first { it.instanceId == copyIid }

            // Resolve expected ids from the bridge's CardRepository (synthetic in
            // tests, client-DB-backed in prod). Either way, the copy must project
            // Forum's Favor's grpId + abilities, NOT Honorbound Page's.
            val repo = bridge.cardRepository
            val forumGrpId =
                repo.findGrpIdByName("Forum's Favor") ?: error("Forum's Favor not in repo")
            val honorboundGrpId =
                repo.findGrpIdByName("Honorbound Page") ?: error("Honorbound Page not in repo")
            val forumAbilityIds =
                repo
                    .findByGrpId(forumGrpId)!!
                    .abilityIds
                    .map { it.first }
                    .toSet()
            val honorboundAbilityIds =
                repo
                    .findByGrpId(honorboundGrpId)!!
                    .abilityIds
                    .map { it.first }
                    .toSet()

            val copyAbilityIds = copyObj.uniqueAbilitiesList.map { it.grpId }.toSet()
            assertSoftly {
                copyObj.grpId shouldBe forumGrpId
                copyAbilityIds shouldBe forumAbilityIds
                copyAbilityIds.intersect(honorboundAbilityIds) shouldBe emptySet()
            }
        }

        session(
            "the opponent's prepared copy appears on the stack in this seat's view",
            puzzle =
                """
                ActivePlayer=AI
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanlibrary=Plains;Plains;Plains;Plains
                aihand=Emeritus of Ideation
                aibattlefield=Island;Island;Island;Island;Island;Island
                ailibrary=Island;Island;Island;Island;Island;Island;Island;Island
                """.trimIndent(),
            turns = 3,
        ) {
            // The stream checks reject a rename from an ended id; the assertions below cover
            // the copy's stack listing and its resolution rename out of the stack.
            // protocol: ObjectIdChanged.orig-not-ended, ObjectIdChanged.resolve-elsewhere-renames
            var wasPrepared = false
            passUntil(maxPasses = 30) {
                val emeritus = ai.getZone(ZoneType.Battlefield).cards.firstOrNull { it.name == "Emeritus of Ideation" }
                if (emeritus?.isPrepared == true) wasPrepared = true
                wasPrepared && emeritus?.isPrepared == false && ai.game.stack.isEmpty
            }.shouldBe(true)

            val states = allMessages.filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
            val copyGrpIds =
                states
                    .flatMap { it.gameObjectsList }
                    .filter { it.zoneId == ZoneIds.EXILE && it.ownerSeatId == 2 }
                    .map { it.grpId }
                    .toSet()
            val stackIds =
                states
                    .flatMap { it.gameObjectsList }
                    .filter { it.zoneId == ZoneIds.STACK && it.grpId in copyGrpIds }
                    .map { it.instanceId }
                    .distinct()
            val repo = bridge.cardRepository
            val face = repo.findLinkedFaceByName(repo.findGrpIdByName("Emeritus of Ideation")!!, "Ancestral Recall")
            assertSoftly {
                face shouldNotBe repo.findGrpIdByName("Ancestral Recall")
                copyGrpIds shouldBe setOf(face)
                stackIds shouldHaveSize 1
            }
            val stackId = stackIds.single()
            val annotations = states.flatMap { it.annotationsList }

            fun AnnotationInfo.int(key: String) = detailsList.firstOrNull { it.key == key }?.valueInt32List?.firstOrNull()

            val rename =
                annotations.singleOrNull {
                    AnnotationType.ObjectIdChanged in it.typeList && it.int(DetailKeys.ORIG_ID) == stackId
                }
            assertSoftly {
                rename.shouldNotBeNull()
                val renamed = rename.int(DetailKeys.NEW_ID)
                annotations.any { transfer ->
                    AnnotationType.ZoneTransfer_af5a in transfer.typeList &&
                        renamed in transfer.affectedIdsList &&
                        transfer.int(DetailKeys.ZONE_SRC) == ZoneIds.STACK &&
                        transfer.detailsList.any { it.key == DetailKeys.CATEGORY && it.valueStringList == listOf("Resolve") }
                } shouldBe true
            }
        }
    })

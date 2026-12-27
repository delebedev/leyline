package leyline.game.snapshot

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.types.SeatId
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.FixturePinned
import leyline.testkit.SessionTest
import leyline.testkit.battlefield
import leyline.testkit.detailInt
import leyline.testkit.detailString
import leyline.testkit.gameStateMessages
import leyline.testkit.hand
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.ParameterType
import wotc.mtgo.gre.external.messaging.Messages.Visibility

private val PUZZLE =
    """
    [metadata]
    Name:Cascade Bloodbraid Elf
    Goal:Survive
    Turns:5
    Difficulty:Easy
    Description:Cast Bloodbraid Elf to trigger Cascade. Library top first nonland is Llanowar Elves (MV 1) — accept the may-cast and it enters battlefield for free without needing a target.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Bloodbraid Elf
    humanbattlefield=Mountain;Mountain;Mountain;Forest;Forest
    humanlibrary=Llanowar Elves;Forest;Forest;Mountain;Mountain;Forest;Mountain;Forest;Mountain;Forest;Mountain;Forest
    aibattlefield=Grizzly Bears
    ailibrary=Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest
    """.trimIndent()

private val DISCOVER_PUZZLE =
    """
    [metadata]
    Name:Discover Geological Appraiser
    Goal:Survive
    Turns:5
    Difficulty:Easy
    Description:Cast Geological Appraiser to discover and cast Llanowar Elves.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Geological Appraiser
    humanbattlefield=Mountain;Mountain;Mountain;Mountain
    humanlibrary=Forest;Llanowar Elves;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain
    aibattlefield=Grizzly Bears
    ailibrary=Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest
    """.trimIndent()

private val ETALI_PUZZLE =
    """
    [metadata]
    Name:Etali free casts past a cascade spell
    Goal:Survive
    Turns:5
    Difficulty:Easy
    Description:Etali exiles Bloodbraid Elf and Llanowar Elves. Casting Bloodbraid Elf first leaves a cascade spell above the resolving Etali trigger when Llanowar Elves is offered.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Etali, Primal Conqueror
    humanbattlefield=Mountain;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain
    humanlibrary=Bloodbraid Elf;Forest;Forest;Mountain;Mountain;Forest;Mountain;Forest;Mountain;Forest;Mountain;Forest
    ailibrary=Llanowar Elves;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest
    """.trimIndent()

/**
 * End-to-end coverage for the trigger-ability projection on the Stack zone.
 *
 * Locks in the contract that the `Ability` GameObject (zone 27) carries:
 *  - `grpId` = the **ability row id** (Cascade=86, per-card Discover row, etc.)
 *  - `objectSourceGrpId` = the **source card's grpId** (the host permanent)
 *
 * These two fields used to collapse to the same value. The
 * [StackAbilityGrpIdResolver.resolveEntryAbilityGrpId] resolver and the
 * [leyline.game.mapping.ZoneMapper.addStackAbilitiesFromSnapshot] spell-vs-trigger
 * filter together produce the decoupled shape — this Cascade test exercises
 * both via the puzzle harness so a regression in either path fails here, in
 * seconds.
 *
 * The free-cast decision carries no CastingTimeOption row. Accepting the cast
 * creates the row on the resulting stack spell.
 */
@FixturePinned
class CascadeDiscoverProjectionTest :
    SessionTest({

        fun noHitDoesNotTrackKnownTop(
            spell: String,
            seed: Long,
        ) {
            session(
                "$spell hides the randomized positions when there is no hit",
                seed = seed,
                forgeCatalog = true,
                fullControl = true,
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=$spell
                    humanbattlefield=Glarb, Calamity's Augur;Mountain;Mountain;Mountain;Forest
                    humanlibrary=Island;Forest;Swamp
                    ailibrary=Plains;Plains;Plains
                    """.trimIndent(),
            ) {
                val other = SeatId(2)
                bridge.cutCoordinator.registerViewer(other)
                castSpellByName(spell) shouldBe true

                fun observerStates() =
                    bridge.cutCoordinator
                        .drain(other)
                        .flatten()
                        .gameStateMessages()
                val before = listOf(allMessages.gameStateMessages(), observerStates())
                val cut = messageSnapshot()
                val sourceGrpId = bridge.cardRepository.findGrpIdByName(spell)
                passUntil(maxPasses = 8) {
                    val triggerIds =
                        allMessages
                            .gameStateMessages()
                            .flatMap { state ->
                                state.gameObjectsList
                                    .filter { it.type == GameObjectType.Ability && it.objectSourceGrpId == sourceGrpId }
                                    .map { it.instanceId }
                            }.toSet()
                    messagesSince(cut).gameStateMessages().any { state ->
                        state.annotationsList.any { AnnotationType.ResolutionComplete in it.typeList && it.affectorId in triggerIds }
                    }
                } shouldBe true
                val after = listOf(messagesSince(cut).gameStateMessages(), observerStates())
                val settledCards = human.getZone(forge.game.zone.ZoneType.Library).cards.map { it.name }
                assertSoftly {
                    settledCards.sorted() shouldBe listOf("Forest", "Island", "Swamp")
                    settledCards.first() shouldNotBe "Island"
                    messagesSince(
                        cut,
                    ).none { it.hasActionsAvailableReq() && it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL } shouldBe
                        true
                    for ((index, frames) in before.zip(after).withIndex()) {
                        val (shown, returned) = frames
                        val old = shown.flatMap { it.zonesList }.last { it.zoneId == ZoneIds.P1_LIBRARY }.objectInstanceIdsList
                        val finalZones = (shown + returned).flatMap { it.zonesList }
                        val settled = finalZones.last { it.zoneId == ZoneIds.P1_LIBRARY }.objectInstanceIdsList
                        val oldTopFace = shown.flatMap { it.gameObjectsList }.lastOrNull { it.instanceId == old.first() && it.grpId != 0 }
                        val objects = returned.flatMap { it.gameObjectsList }
                        val topFace = objects.lastOrNull { it.instanceId == settled.first() && it.grpId != 0 }
                        val hidden = settled.drop(1).toSet()
                        val rows = returned.flatMap { it.annotationsList }
                        val puts =
                            rows.filter {
                                AnnotationType.ZoneTransfer_af5a in it.typeList &&
                                    it.detailInt("zone_src") == ZoneIds.EXILE &&
                                    it.detailInt("zone_dest") == ZoneIds.P1_LIBRARY
                            }
                        // protocol: IdentityAndZones.own-library-look, ZoneTransfer.library-put
                        oldTopFace?.grpId shouldBe if (index == 0) bridge.cardRepository.findGrpIdByName("Island") else null
                        oldTopFace?.visibility shouldBe if (index == 0) Visibility.Private else null
                        settled.size shouldBe old.size
                        settled.intersect(old.toSet()) shouldBe emptySet()
                        topFace?.grpId shouldBe if (index == 0) bridge.cardRepository.findGrpIdByName(settledCards.first()) else null
                        finalZones.last { it.zoneId == ZoneIds.P2_LIBRARY }.objectInstanceIdsList shouldBe
                            shown.flatMap { it.zonesList }.last { it.zoneId == ZoneIds.P2_LIBRARY }.objectInstanceIdsList
                        puts.map { it.affectedIdsList.single() } shouldBe settled
                        puts.all { it.detailString("category") == "Put" } shouldBe true
                        rows.none {
                            AnnotationType.ObjectIdChanged in it.typeList && it.detailInt("new_id") in settled
                        } shouldBe true
                        // protocol: InstanceRevealedToOpponent.not-library
                        returned
                            .flatMap { it.persistentAnnotationsList }
                            .filter { AnnotationType.InstanceRevealedToOpponent in it.typeList }
                            .map { it.affectorId }
                            .intersect(settled.toSet()) shouldBe emptySet()
                        objects.none { it.instanceId in hidden || it.parentId in hidden } shouldBe true
                        val revealed = objects.filter { it.type == GameObjectType.RevealedCard }.distinctBy { it.instanceId }
                        revealed.map { it.grpId }.toSet() shouldBe settledCards.map { bridge.cardRepository.findGrpIdByName(it) }.toSet()
                        revealed.map { it.instanceId }.intersect(settled.toSet()) shouldBe emptySet()
                    }
                }
            }
        }

        noHitDoesNotTrackKnownTop("Geological Appraiser", seed = 42)
        noHitDoesNotTrackKnownTop("Bloodbraid Elf", seed = 42)

        session(
            "Etali free cast after a cascade spell casts the picked spell",
            forgeCatalog = true,
            puzzle = ETALI_PUZZLE,
        ) {
            castSpellByName("Etali, Primal Conqueror") shouldBe true
            passUntil(maxPasses = 8) { hasPendingSelectNPrompt() } shouldBe true
            val etali = human.battlefield.iid("Etali, Primal Conqueror")
            val opening = allMessages.gameStateMessages().flatMap { it.annotationsList }
            val trigger =
                opening
                    .single { AnnotationType.AbilityInstanceCreated in it.typeList && it.affectorId == etali }
                    .affectedIdsList
                    .single()
            opening.any { AnnotationType.ResolutionStart in it.typeList && it.affectorId == trigger } shouldBe true
            val bloodbraid = human.getZone(forge.game.zone.ZoneType.Exile).cards.single { it.name == "Bloodbraid Elf" }
            val beforeBloodbraid = messageSnapshot()
            respondToSelectN(listOf(bridge.instanceId(bloodbraid)))
            passUntil(maxPasses = 4) { hasPendingSelectNPrompt() } shouldBe true

            // Etali is still choosing spells. The newly cast Elf waits above its trigger.
            val castRows = messagesSince(beforeBloodbraid).gameStateMessages().flatMap { it.annotationsList }
            val transfer =
                castRows.single {
                    AnnotationType.ZoneTransfer_af5a in it.typeList && it.detailString("category") == "CastSpell"
                }
            val elfId = transfer.affectedIdsList.single()
            assertSoftly {
                transfer.detailInt("zone_src") shouldBe ZoneIds.EXILE
                transfer.detailInt("zone_dest") shouldBe ZoneIds.STACK
                castRows.none { AnnotationType.ResolutionStart in it.typeList && it.affectorId == elfId } shouldBe true
            }

            val elves = ai.getZone(forge.game.zone.ZoneType.Exile).cards.single { it.name == "Llanowar Elves" }
            val beforeElves = messageSnapshot()
            respondToSelectN(listOf(bridge.instanceId(elves)))
            val battlefield = human.getZone(forge.game.zone.ZoneType.Battlefield)
            passUntil(maxPasses = 12) { battlefield.cards.any { it.name == "Llanowar Elves" } } shouldBe true
            val closing = messagesSince(beforeElves).gameStateMessages().flatMap { it.annotationsList }
            assertSoftly {
                closing.any { AnnotationType.ResolutionComplete in it.typeList && it.affectorId == trigger } shouldBe true
                // The pick was the decision: no second yes/no and no free-cast window (#1060).
                messagesSince(beforeElves).none {
                    it.hasOptionalActionMessage() ||
                        (it.hasActionsAvailableReq() && it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL)
                } shouldBe true
                isGameOver() shouldBe false
            }
        }

        session(
            "Discover free cast asks for its kicker; Done casts it unkicked",
            forgeCatalog = true,
            fullControl = true,
            puzzle =
                DISCOVER_PUZZLE
                    .replace("Llanowar Elves", "Into the Roil")
                    .replace(
                        "humanbattlefield=Mountain;Mountain;Mountain;Mountain",
                        "humanbattlefield=Mountain;Mountain;Mountain;Mountain;Island;Island",
                    ),
        ) {
            val handSize = human.getZone(forge.game.zone.ZoneType.Hand).size()
            holdNextOptionalAction()
            castSpellByName("Geological Appraiser") shouldBe true
            passUntil(maxPasses = 8) {
                allMessages.any { it.hasActionsAvailableReq() && it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL }
            } shouldBe true
            val beforeCast = messageSnapshot()
            respondToOptionalAction(accept = true)
            messagesSince(beforeCast).any { it.hasCastingTimeOptionsReq() } shouldBe true
            respondToOptionalCost(0)
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            passUntil(maxPasses = 12) { runCatching { ai.hand.card("Grizzly Bears") }.isSuccess } shouldBe true

            assertSoftly {
                ai.hand.card("Grizzly Bears").name shouldBe "Grizzly Bears"
                human.getZone(forge.game.zone.ZoneType.Hand).size() shouldBe handSize - 1
            }
        }

        // protocol: Cascade.window, Cascade.offer, Cascade.no-inactive
        session(
            "Cascade trigger StackEntry resolves grpId=86 and source-card grpId independently",
            puzzle = PUZZLE,
        ) {
            val before = messageSnapshot()
            holdNextOptionalAction()
            val cast = castSpellByName("Bloodbraid Elf")
            cast shouldBe true

            val bbeGrpId = bridge.cardRepository.findGrpIdByName("Bloodbraid Elf")!!
            val projectedStates = messagesSince(before).gameStateMessages()
            val cascadeEntry =
                projectedStates
                    .flatMap { it.gameObjectsList }
                    .filter {
                        it.type == GameObjectType.Ability &&
                            it.grpId == KeywordAbilityIds.CASCADE &&
                            it.objectSourceGrpId == bbeGrpId
                    }.distinctBy { it.instanceId }
                    .single()
            val triggeringObject =
                projectedStates
                    .flatMap { it.persistentAnnotationsList }
                    .filter { AnnotationType.TriggeringObject in it.typeList }
                    .distinctBy { it.id }
                    .single()
            val triggeringSource =
                projectedStates
                    .flatMap { it.gameObjectsList }
                    .first { it.instanceId == triggeringObject.affectedIdsList.single() }
            val freeCastRequest =
                allMessages.last { it.hasActionsAvailableReq() && it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL }
            val freeCastActions = freeCastRequest.actionsAvailableReq.actionsList
            val freeCast = freeCastActions.single { it.actionType == ActionType.Cast }
            val exileCard = projectedStates.flatMap { it.gameObjectsList }.first { it.instanceId == freeCast.instanceId }
            val mixedStack =
                projectedStates.flatMap { it.zonesList }.first {
                    it.zoneId == ZoneIds.STACK &&
                        it.objectInstanceIdsList.containsAll(listOf(cascadeEntry.instanceId, triggeringSource.instanceId))
                }
            // protocol: ActionsAvailableReq.permission-window, ActionsAvailableReq.permission-actions
            assertSoftly {
                mixedStack.objectInstanceIdsList shouldContainExactly listOf(cascadeEntry.instanceId, triggeringSource.instanceId)
                cascadeEntry.grpId shouldBe KeywordAbilityIds.CASCADE
                cascadeEntry.grpId shouldBe 86
                cascadeEntry.objectSourceGrpId shouldBe bbeGrpId
                triggeringSource.grpId shouldBe bbeGrpId
                triggeringSource.zoneId shouldBe ZoneIds.STACK
                triggeringObject.detailInt("source_zone") shouldBe ZoneIds.STACK
                projectedStates.flatMap { it.persistentAnnotationsList }.none {
                    AnnotationType.CastingTimeOption in it.typeList
                } shouldBe true
                exileCard.zoneId shouldBe ZoneIds.EXILE
                freeCastRequest.allowCancel shouldBe AllowCancel.No_a526
                freeCastActions.map { it.actionType } shouldBe listOf(ActionType.Cast, ActionType.Pass)
                freeCastRequest.actionsAvailableReq.inactiveActionsList shouldBe emptyList()
                freeCast.grpId shouldBe exileCard.grpId
                freeCast.instanceId shouldBe exileCard.instanceId
                freeCast.abilityGrpId shouldBe KeywordAbilityIds.CASCADE
                freeCast.sourceId shouldBe cascadeEntry.instanceId
                freeCast.alternativeGrpId shouldBe 149
                freeCast.alternativeSourceZcid shouldBe triggeringSource.instanceId
                freeCastRequest.prompt.parametersList.map { it.parameterName } shouldBe listOf("CardId")
                freeCastRequest.prompt.parametersList.map { it.type } shouldBe listOf(ParameterType.Number)
                freeCastRequest.prompt.parametersList.map { it.numberValue } shouldBe listOf(triggeringSource.instanceId)
                require(cascadeEntry.grpId != cascadeEntry.objectSourceGrpId) {
                    "ability grpId and sourceCardGrpId collapsed back to the same value"
                }
            }

            val cascadeStart =
                projectedStates.flatMap { it.annotationsList }.single {
                    AnnotationType.ResolutionStart in it.typeList && it.affectorId == cascadeEntry.instanceId
                }
            cascadeStart.affectorId shouldBe mixedStack.getObjectInstanceIds(0)
            val beforeCast = messageSnapshot()
            respondToOptionalAction(accept = true)
            val castStates = messagesSince(beforeCast).gameStateMessages()
            val cascadeCompletion =
                castStates.flatMap { it.annotationsList }.single {
                    AnnotationType.ResolutionComplete in it.typeList && it.affectorId == cascadeStart.affectorId
                }
            cascadeCompletion.detailInt("grpid") shouldBe cascadeStart.detailInt("grpid")
            val castingTimeOption =
                castStates
                    .flatMap { it.persistentAnnotationsList }
                    .filter { AnnotationType.CastingTimeOption in it.typeList }
                    .distinctBy { it.id }
                    .single()
            val castableCard =
                castStates
                    .flatMap { it.gameObjectsList }
                    .first { it.instanceId == castingTimeOption.affectedIdsList.single() }
            assertSoftly {
                castingTimeOption.detailInt("type") shouldBe CastingTimeOptionType.CastThroughAbility.number
                castingTimeOption.detailInt("alternateCostGrpId") shouldBe 149
                castingTimeOption.detailInt("castAbilityGrpId") shouldBe KeywordAbilityIds.CASCADE
                castableCard.grpId shouldBe bridge.cardRepository.findGrpIdByName("Llanowar Elves")
                castableCard.zoneId shouldBe ZoneIds.STACK
                castingTimeOption.affectedIdsList shouldBe listOf(castingTimeOption.affectorId)
                castingTimeOption.affectedIdsList shouldNotBe listOf(triggeringSource.instanceId)
                castStates.flatMap { it.diffDeletedPersistentAnnotationIdsList } shouldContain castingTimeOption.id
            }
        }

        // protocol: Cascade.residue, Discover.residue, Adventure.remap, ZoneTransfer.library-put
        data class ReturnCase(
            val residue: String,
            val cascade: Boolean = false,
            val accept: Boolean = true,
            val seed: Long = 42,
            val expectedTail: List<String> = emptyList(),
        )

        val cases =
            listOf(
                ReturnCase("Forest;Island;Plains"),
                ReturnCase("Forest;Virtue of Persistence;Island", accept = false),
                ReturnCase("Island", cascade = true, expectedTail = listOf("Island")),
                ReturnCase("Island;Plains;Swamp", cascade = true, seed = 17, expectedTail = listOf("Swamp", "Plains", "Island")),
                ReturnCase("Island;Plains;Swamp", cascade = true, seed = 53, expectedTail = listOf("Plains", "Island", "Swamp")),
                ReturnCase(
                    "Island;Virtue of Persistence;Swamp",
                    cascade = true,
                    seed = 17,
                    expectedTail = listOf("Swamp", "Virtue of Persistence", "Island"),
                ),
                ReturnCase(
                    "Island;Virtue of Persistence;Swamp",
                    cascade = true,
                    seed = 53,
                    expectedTail = listOf("Virtue of Persistence", "Island", "Swamp"),
                ),
            )
        for (case in cases) {
            val (residue, cascade, accept) = case
            val spell = if (cascade) "Bloodbraid Elf" else "Geological Appraiser"
            val puzzle =
                if (cascade) {
                    PUZZLE
                        .replace("Mountain;Mountain;Mountain;Forest;Forest", "Mountain;Mountain;Forest;Forest")
                        .replace(Regex("humanlibrary=.*"), "humanlibrary=$residue;Llanowar Elves;Forest;Mountain;Forest;Mountain")
                } else {
                    DISCOVER_PUZZLE
                        .replace("humanlibrary=Forest;", "humanlibrary=$residue;")
                        .replace("humanbattlefield=", "humanbattlefield=Glarb, Calamity's Augur;")
                }
            session(
                "$spell returns $residue with only knowable positions on both feeds (seed ${case.seed})",
                puzzle = puzzle,
                seed = case.seed,
                fullControl = cascade,
            ) {
                val other = SeatId(2)
                bridge.cutCoordinator.registerViewer(other)
                holdNextOptionalAction()
                castSpellByName(spell) shouldBe true
                if (cascade) {
                    passUntil(maxPasses = 8) { allMessages.any { it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL } } shouldBe true
                }
                val offer = allMessages.last { it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL }.actionsAvailableReq
                val hit = offer.actionsList.single { it.actionType == ActionType.Cast }
                val before =
                    listOf(
                        allMessages.gameStateMessages(),
                        bridge.cutCoordinator
                            .drain(other)
                            .flatten()
                            .gameStateMessages(),
                    )
                val cut = messageSnapshot()
                respondToOptionalAction(accept)
                if (cascade) {
                    passUntil(maxPasses = 8) { human.creaturesInPlay.size == 2 } shouldBe true
                    human
                        .getZone(ZoneType.Library)
                        .cards
                        .map { it.name }
                        .takeLast(case.expectedTail.size) shouldBe case.expectedTail
                }
                val after =
                    listOf(
                        messagesSince(cut).gameStateMessages(),
                        bridge.cutCoordinator
                            .drain(other)
                            .flatten()
                            .gameStateMessages(),
                    )
                for ((index, frames) in before.zip(after).withIndex()) {
                    val (shown, returned) = frames
                    val public = shown.flatMap { it.gameObjectsList }.filter { it.zoneId == ZoneIds.EXILE }
                    val revealed = public.filter { it.type == GameObjectType.Card && it.instanceId != hit.instanceId }
                    val old = revealed.map { it.instanceId }.toSet()
                    val names = residue.split(';')
                    old.size shouldBe names.size
                    revealed.map { it.grpId }.toSet() shouldBe names.map { bridge.cardRepository.findGrpIdByName(it) }.toSet()
                    if ("Virtue" in residue) public.any { it.type == GameObjectType.Adventure_a4aa && it.parentId in old } shouldBe true
                    val prefix = shown.flatMap { it.zonesList }.last { it.zoneId == ZoneIds.P1_LIBRARY }.objectInstanceIdsList
                    if (cascade) {
                        prefix.size shouldBe 4
                    } else {
                        shown.flatMap { it.gameObjectsList }.any { it.instanceId == prefix.first() && it.grpId != 0 } shouldBe (index == 0)
                    }
                    val zones = returned.flatMap { it.zonesList }
                    val library = zones.first { it.zoneId == ZoneIds.P1_LIBRARY }.objectInstanceIdsList
                    val bottom = library.drop(prefix.size)
                    val rows = returned.flatMap { it.annotationsList }
                    val moves = rows.filter { AnnotationType.ZoneTransfer_af5a in it.typeList && it.detailInt("zone_src") == ZoneIds.EXILE }
                    val puts = moves.filter { it.detailInt("zone_dest") == ZoneIds.P1_LIBRARY }
                    assertSoftly {
                        library.take(prefix.size) shouldBe prefix
                        bottom.size shouldBe old.size
                        bottom.none { it in old } shouldBe true
                        rows.none { AnnotationType.Shuffle in it.typeList } shouldBe true
                        puts.map { it.affectedIdsList.single() } shouldBe bottom
                        puts.all { it.detailString("category") == "Put" && it.affectorId == hit.sourceId } shouldBe true
                        val chosen = moves.single { it !in puts }
                        chosen.detailInt("zone_dest") shouldBe if (accept) ZoneIds.STACK else ZoneIds.P1_HAND
                        if (cascade) {
                            val cast = returned.single { chosen in it.annotationsList }
                            cast.annotationsList.containsAll(puts) shouldBe true
                            cast.annotationsList.any { AnnotationType.UserActionTaken in it.typeList } shouldBe true
                        }
                        val renames = rows.filter { AnnotationType.ObjectIdChanged in it.typeList }
                        renames.single { it.detailInt("orig_id") == hit.instanceId }.detailInt("new_id") shouldBe
                            chosen.affectedIdsList.single()
                        val links =
                            renames.filter {
                                it.detailInt("orig_id") in old || it.detailInt("new_id") in bottom
                            }
                        if (old.size == 1) {
                            links.single().detailInt("orig_id") shouldBe old.single()
                            links.single().detailInt("new_id") shouldBe bottom.single()
                        } else {
                            links.size shouldBe 0
                        }
                        val retirements = zones.filter { it.zoneId == ZoneIds.LIMBO }.map { it.objectInstanceIdsList.filter(old::contains) }
                        retirements.last() shouldBe old.sorted()
                        retirements.all { it == it.sorted() } shouldBe true
                        returned.flatMap { it.gameObjectsList }.none { it.instanceId in bottom || it.parentId in bottom } shouldBe true
                        returned.flatMap { it.diffDeletedInstanceIdsList }.none { it in bottom } shouldBe true
                    }
                }
            }
        }

        // protocol: Discover.window, Discover.offer, Discover.inactive-reveals
        session(
            "Discover accepted free cast carries its per-card ability identity",
            puzzle = DISCOVER_PUZZLE,
        ) {
            val before = messageSnapshot()
            holdNextOptionalAction()
            castSpellByName("Geological Appraiser") shouldBe true

            val projectedStates = messagesSince(before).gameStateMessages()
            val appraiser =
                projectedStates
                    .flatMap { it.gameObjectsList }
                    .last {
                        it.grpId == bridge.cardRepository.findGrpIdByName("Geological Appraiser") &&
                            it.zoneId == ZoneIds.BATTLEFIELD
                    }
            val discoverEntry =
                projectedStates
                    .flatMap { it.gameObjectsList }
                    .filter { it.type == GameObjectType.Ability && it.grpId == 169_621 }
                    .distinctBy { it.instanceId }
                    .single()
            val freeCastRequest =
                allMessages.last { it.hasActionsAvailableReq() && it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL }
            val freeCastActions = freeCastRequest.actionsAvailableReq.actionsList
            val freeCast = freeCastActions.single { it.actionType == ActionType.Cast }
            val exileCard = projectedStates.flatMap { it.gameObjectsList }.first { it.instanceId == freeCast.instanceId }
            val skippedCard =
                projectedStates.flatMap { it.gameObjectsList }.first {
                    it.grpId == bridge.cardRepository.findGrpIdByName("Forest") && it.zoneId == ZoneIds.EXILE
                }
            val inactive = freeCastRequest.actionsAvailableReq.inactiveActionsList.single()
            // protocol: ActionsAvailableReq.permission-window, ActionsAvailableReq.permission-actions
            assertSoftly {
                projectedStates.flatMap { it.persistentAnnotationsList }.none {
                    AnnotationType.CastingTimeOption in it.typeList
                } shouldBe true
                exileCard.zoneId shouldBe ZoneIds.EXILE
                freeCastRequest.allowCancel shouldBe AllowCancel.No_a526
                freeCastActions.map { it.actionType } shouldBe listOf(ActionType.Cast, ActionType.Pass)
                freeCast.grpId shouldBe exileCard.grpId
                freeCast.instanceId shouldBe exileCard.instanceId
                freeCast.abilityGrpId shouldBe 169_621
                freeCast.sourceId shouldBe discoverEntry.instanceId
                freeCast.alternativeGrpId shouldBe 149
                freeCast.alternativeSourceZcid shouldBe appraiser.instanceId
                freeCastRequest.prompt.parametersList.map { it.parameterName } shouldBe listOf("CardId")
                freeCastRequest.prompt.parametersList.map { it.type } shouldBe listOf(ParameterType.Number)
                freeCastRequest.prompt.parametersList.map { it.numberValue } shouldBe listOf(appraiser.instanceId)
                inactive.actionType shouldBe ActionType.Play_add3
                inactive.grpId shouldBe skippedCard.grpId
                inactive.instanceId shouldBe skippedCard.instanceId
                inactive.abilityGrpId shouldBe 169_621
                inactive.sourceId shouldBe discoverEntry.instanceId
            }

            val beforeCast = messageSnapshot()
            respondToOptionalAction(accept = true)
            val castStates = messagesSince(beforeCast).gameStateMessages()
            val bottom =
                castStates
                    .flatMap { it.zonesList }
                    .first { it.zoneId == ZoneIds.P1_LIBRARY }
                    .objectInstanceIdsList
                    .last()
            castStates.flatMap { it.annotationsList }.any {
                AnnotationType.ObjectIdChanged in it.typeList &&
                    it.detailInt("orig_id") == skippedCard.instanceId &&
                    it.detailInt("new_id") == bottom
            } shouldBe true
            val castingTimeOption =
                castStates
                    .flatMap { it.persistentAnnotationsList }
                    .filter { AnnotationType.CastingTimeOption in it.typeList }
                    .distinctBy { it.id }
                    .single()
            val castableCard =
                castStates
                    .flatMap { it.gameObjectsList }
                    .first { it.instanceId == castingTimeOption.affectedIdsList.single() }

            assertSoftly {
                castingTimeOption.detailInt("type") shouldBe CastingTimeOptionType.CastThroughAbility.number
                castingTimeOption.detailInt("alternateCostGrpId") shouldBe 149
                castingTimeOption.detailInt("castAbilityGrpId") shouldBe 169_621
                castableCard.grpId shouldBe bridge.cardRepository.findGrpIdByName("Llanowar Elves")
                castableCard.zoneId shouldBe ZoneIds.STACK
                castingTimeOption.affectedIdsList shouldBe listOf(castingTimeOption.affectorId)
                castStates.flatMap { it.diffDeletedPersistentAnnotationIdsList } shouldContain castingTimeOption.id
            }
        }
    })

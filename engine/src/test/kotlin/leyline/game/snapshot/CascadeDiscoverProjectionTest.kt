package leyline.game.snapshot

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.BoardTag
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

        tags(BoardTag)

        session(
            "Etali free cast after a cascade spell keeps the optional cast prompt",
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
            holdNextOptionalAction()
            val beforeElves = messageSnapshot()
            respondToSelectN(listOf(bridge.instanceId(elves)))
            val offer = messagesSince(beforeElves).last { it.hasOptionalActionMessage() }
            offer.prompt.parametersList
                .single()
                .numberValue shouldBe bridge.instanceId(elves)
            messagesSince(beforeElves).none {
                it.hasActionsAvailableReq() && it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL
            } shouldBe true

            respondToOptionalAction(accept = true)
            val battlefield = human.getZone(forge.game.zone.ZoneType.Battlefield)
            passUntil(maxPasses = 12) { battlefield.cards.any { it.name == "Llanowar Elves" } } shouldBe true
            val closing = messagesSince(beforeElves).gameStateMessages().flatMap { it.annotationsList }
            closing.any { AnnotationType.ResolutionComplete in it.typeList && it.affectorId == trigger } shouldBe true
            isGameOver() shouldBe false
        }

        session(
            "Discover free cast declines unchosen kicker despite available mana",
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
            messagesSince(beforeCast).none { it.hasCastingTimeOptionsReq() } shouldBe true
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

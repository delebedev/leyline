package leyline.mechanics.flashback

import forge.game.keyword.Keyword
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.coord.resolveActionOffer
import leyline.bridge.handoff.ActionResponseKey
import leyline.game.data.KeywordAbilityIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.detailString
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

private fun puzzle(
    islands: Int,
    grant: String? = "Snapcaster Mage",
    permanent: String? = null,
    graveyard: String = "Think Twice;Unsummon",
    otherLands: List<String> = emptyList(),
) = """
    [metadata]
    Name:Graveyard grants
    Goal:Cast Think Twice
    Turns:5
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=${listOfNotNull(grant, "Ornithopter").joinToString(";")}
    humangraveyard=$graveyard
    aibattlefield=Grizzly Bears
    humanbattlefield=${(List(islands) { "Island" } + otherLands + listOfNotNull(permanent)).joinToString(";")}
    humanlibrary=Plains;Plains;Plains;Plains
    ailibrary=Forest;Forest;Forest;Forest
    """.trimIndent()

private fun MatchFlowHarness.snapcaster(): Int {
    val iid = human.graveyard.iid("Think Twice")
    castSpellByName("Snapcaster Mage") shouldBe true
    passUntil(maxPasses = 6) { allMessages.last().hasSelectTargetsReq() } shouldBe true
    selectTargets(listOf(iid))
    passUntilResolved()
    tappedLands() shouldBe 2
    return iid
}

private fun MatchFlowHarness.tappedLands() = human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped }

private fun MatchFlowHarness.offers() = allMessages.single { it.msgId == latestPromptMsgId() }.actionsAvailableReq

private fun Action.reply() =
    Action
        .newBuilder()
        .setActionType(actionType)
        .setInstanceId(instanceId)
        .setAlternativeGrpId(alternativeGrpId)
        .build()

private fun MatchFlowHarness.rejects(reply: Action) {
    val pending = checkNotNull(bridge.actionBridge(seatId).getPending())
    val catalog =
        bridge.cutCoordinator.actions
            .actionOffersForTest(pending.actionId)
            .mapIndexed { index, offer -> index.toLong() to offer }
            .groupBy { ActionResponseKey.from(it.second.action) }
    resolveActionOffer(catalog, reply) shouldBe null
}

private fun MatchFlowHarness.grant(
    iid: Int,
    cost: String,
    source: Int? = null,
): Int {
    val frames = allMessages.gameStateMessages()
    val rows = frames.flatMap { it.persistentAnnotationsList }.filter { it.affectedIdsList == listOf(iid) }
    val dynamic = rows.first { AnnotationType.DynamicAbility in it.typeList && it.detailString("cost") == cost }
    val id = dynamic.detailInt("grpid")
    val add = rows.first { AnnotationType.AddAbility_af5a in it.typeList && it.detailInt("grpid") == id }
    val card = frames.flatMap { it.gameObjectsList }.last { it.instanceId == iid }
    // protocol: DynamicAbility.row, DynamicAbility.base, DynamicAbility.cost, AddAbility.unique-ability-slot
    assertSoftly {
        dynamic.detailInt("base_grpid") shouldBe KeywordAbilityIds.FLASHBACK
        dynamic.detailString("cost") shouldBe cost
        card.uniqueAbilitiesList.single { it.grpId == id }.id shouldBe add.detailInt("UniqueAbilityId")
        if (source != null) add.affectorId shouldBe source
    }
    return id
}

private fun MatchFlowHarness.assertRetired(iid: Int) {
    val frames = allMessages.gameStateMessages()
    val rows =
        frames.flatMap { it.persistentAnnotationsList }.filter {
            it.affectedIdsList == listOf(iid) &&
                (AnnotationType.DynamicAbility in it.typeList || AnnotationType.AddAbility_af5a in it.typeList)
        }
    val ids = rows.map { it.id }.distinct()
    ids.size shouldBe 2
    frames.flatMap { it.diffDeletedPersistentAnnotationIdsList } shouldContainAll ids
}

class GrantedFlashbackTest :
    SessionTest({
        for ((remaining, spend) in listOf(2 to 2, 3 to 2, 3 to 3)) {
            session("with $remaining Islands left after Snapcaster choose to pay $spend for Think Twice", puzzle = puzzle(remaining + 2)) {
                val iid = snapcaster()
                val active = offers().actionsList.filter { it.instanceId == iid && it.actionType == ActionType.Cast }
                active.map { it.manaCostList.sumOf { part -> part.count } }.sorted() shouldBe
                    if (remaining == 2) listOf(2) else listOf(2, 3)
                val generated = grant(iid, "{o1oU}", human.battlefield.iid("Snapcaster Mage"))
                val printed = bridge.cardRepository.findKeywordAbilityGrpId(active.first().grpId, KeywordAbilityIds.FLASHBACK)!!
                generated shouldNotBe printed
                val both = active + offers().inactiveActionsList.filter { it.instanceId == iid }
                // protocol: DynamicAbility.offer, Flashback.offer
                both.map { it.alternativeGrpId }.sorted() shouldBe listOf(printed, generated).sorted()
                for (offer in both) {
                    offer.abilityGrpId shouldBe offer.alternativeGrpId
                    offer.manaCostList.map { it.abilityGrpId }.toSet() shouldBe setOf(offer.alternativeGrpId)
                }
                val selected = if (spend == 2) generated else printed
                val reply = active.single { it.alternativeGrpId == selected }.reply()
                val start = messageSnapshot()
                submitAction(reply)
                passUntilResolved()
                val frames = messagesSince(start).gameStateMessages()
                val marker = frames.flatMap { it.persistentAnnotationsList }.first { AnnotationType.CastingTimeOption in it.typeList }
                val accepted =
                    frames.flatMap { it.annotationsList }.single {
                        AnnotationType.UserActionTaken in it.typeList && it.detailInt("actionType") == ActionType.Cast.number
                    }
                // protocol: DynamicAbility.cast-marker, Flashback.cast-marker, Flashback.resolve-exile
                // protocol: Flashback.accepted
                assertSoftly {
                    accepted.detailInt("alternativeGrpId") shouldBe selected
                    accepted.detailInt("abilityGrpId") shouldBe selected
                    marker.detailInt("type") shouldBe 13
                    marker.detailInt("alternateCostGrpId") shouldBe selected
                    marker.detailInt("castAbilityGrpId") shouldBe selected
                    tappedLands() shouldBe 2 + spend
                    human.getCardsIn(ZoneType.Hand).size shouldBe 2
                    human.exile.iid("Think Twice") shouldNotBe iid
                }
                rejects(reply)
                assertRetired(iid)
            }
        }

        session("expiry rejects the grant and preserves the printed flashback", puzzle = puzzle(5)) {
            val iid = snapcaster()
            val generated = grant(iid, "{o1oU}")
            val casts = offers().actionsList.filter { it.instanceId == iid }
            val stale = casts.single { it.alternativeGrpId == generated }.reply()
            val printed = casts.single { it.alternativeGrpId != generated }.reply()
            passUntilTurn(3, maxPasses = 80)
            offers().actionsList.single { it.instanceId == iid }.reply() shouldBe printed
            rejects(stale)
            assertRetired(iid)
            submitAction(printed)
            passUntilResolved()
            human.exile.iid("Think Twice") shouldNotBe iid
        }

        val lier = "Lier, Disciple of the Drowned"
        for (face in listOf("Alive", "Well")) {
            session(
                "Lier can flash back $face but not fuse Alive // Well from the graveyard",
                puzzle =
                    puzzle(
                        0,
                        grant = null,
                        permanent = lier,
                        graveyard = "Alive // Well",
                        otherLands = List(4) { "Forest" } + "Plains",
                    ),
            ) {
                val iid = human.graveyard.iid("Alive // Well")
                val casts = offers().actionsList.filter { it.actionType == ActionType.Cast && it.instanceId == iid }
                val byFace = casts.associateBy { bridge.cardRepository.findNameByGrpId(it.grpId) }
                byFace.mapValues { (_, action) -> action.manaCostList.sumOf { it.count } } shouldBe mapOf("Alive" to 4, "Well" to 1)
                casts.size shouldBe 2
                val source = human.battlefield.iid(lier)
                val alive = grant(iid, "{o3oG}", source)
                val well = grant(iid, "{oW}", source)
                assertSoftly {
                    alive shouldNotBe well
                    byFace.getValue("Alive").alternativeGrpId shouldBe alive
                    byFace.getValue("Well").alternativeGrpId shouldBe well
                }

                val selected = byFace.getValue(face)
                val start = messageSnapshot()
                submitAction(selected.reply())
                passUntilResolved()
                val marker =
                    messagesSince(start)
                        .gameStateMessages()
                        .flatMap { it.persistentAnnotationsList }
                        .first { AnnotationType.CastingTimeOption in it.typeList }
                assertSoftly {
                    marker.detailInt("alternateCostGrpId") shouldBe selected.alternativeGrpId
                    human.getCardsIn(ZoneType.Battlefield).count { it.isToken } shouldBe if (face == "Alive") 1 else 0
                    human.life shouldBe if (face == "Alive") 20 else 22
                    tappedLands() shouldBe if (face == "Alive") 4 else 1
                    human.exile.iid("Alive // Well") shouldNotBe iid
                }
            }
        }

        session(
            "overlapping temporary flashback grants still offer both split halves",
            puzzle =
                puzzle(
                    5,
                    grant = "Past in Flames;Snapcaster Mage",
                    graveyard = "Alive // Well",
                    otherLands = List(7) { "Forest" } + listOf("Mountain", "Plains", "Plains"),
                ),
        ) {
            val iid = human.graveyard.iid("Alive // Well")
            castSpellByName("Past in Flames") shouldBe true
            passUntilResolved()
            castSpellByName("Snapcaster Mage") shouldBe true
            passUntil(maxPasses = 6) { allMessages.last().hasSelectTargetsReq() } shouldBe true
            selectTargets(listOf(iid))
            passUntilResolved()

            val card = human.graveyard.card("Alive // Well")
            card.changedCardKeywords.cellSet().count { grant -> grant.value.keywords.any { it.keyword == Keyword.FLASHBACK } } shouldBe 2
            val casts = offers().actionsList.filter { it.actionType == ActionType.Cast && it.instanceId == iid }
            val byFace = casts.groupBy { bridge.cardRepository.findNameByGrpId(it.grpId) }
            assertSoftly {
                byFace.mapValues { (_, actions) -> actions.map { it.manaCostList.sumOf { part -> part.count } }.toSet() } shouldBe
                    mapOf("Alive" to setOf(4), "Well" to setOf(1))
                casts.map { it.alternativeGrpId }.toSet().size shouldBe 4
            }
            val tapped = tappedLands()
            submitAction(byFace.getValue("Well").first().reply())
            passUntilResolved()
            assertSoftly {
                human.life shouldBe 22
                tappedLands() shouldBe tapped + 1
                human.exile.iid("Alive // Well") shouldNotBe iid
            }
        }

        session("Lier's static flashback lets two Islands cast Think Twice", puzzle = puzzle(2, grant = null, permanent = lier)) {
            val iid = human.graveyard.iid("Think Twice")
            val source = human.battlefield.iid(lier)
            val actions = offers()
            val active = actions.actionsList.single { it.actionType == ActionType.Cast && it.instanceId == iid }
            val inactive = actions.inactiveActionsList.single { it.actionType == ActionType.Cast && it.instanceId == iid }
            assertSoftly {
                active.manaCostList.sumOf { it.count } shouldBe 2
                inactive.manaCostList.sumOf { it.count } shouldBe 3
                active.alternativeGrpId shouldNotBe inactive.alternativeGrpId
                active.alternativeGrpId shouldBe grant(iid, "{o1oU}", source)
            }
            val cardsInHand = human.getCardsIn(ZoneType.Hand).size
            submitAction(active.reply())
            passUntilResolved()
            assertSoftly {
                tappedLands() shouldBe 2
                human.getCardsIn(ZoneType.Hand).size shouldBe cardsInHand + 1
                human.exile.iid("Think Twice") shouldNotBe iid
            }
        }

        session(
            "Past in Flames gives each graveyard card its own cost and identity",
            puzzle = puzzle(8, "Past in Flames", otherLands = listOf("Mountain")),
        ) {
            castSpellByName("Past in Flames") shouldBe true
            passUntilResolved()
            val tapped = tappedLands()
            val think = human.graveyard.iid("Think Twice")
            val bounce = human.graveyard.iid("Unsummon")
            val first = grant(think, "{o1oU}")
            val second = grant(bounce, "{oU}")
            first shouldNotBe second
            for ((iid, id) in listOf(think to first, bounce to second)) {
                offers().actionsList.single { it.instanceId == iid && it.alternativeGrpId == id }.abilityGrpId shouldBe id
            }
            val start = messageSnapshot()
            val unsummon = offers().actionsList.single { it.instanceId == bounce }
            unsummon.manaCostList.sumOf { it.count } shouldBe 1
            submitAction(unsummon.reply())
            val targeting = messagesSince(start).gameStateMessages().flatMap { it.persistentAnnotationsList }
            targeting.first { AnnotationType.CastingTimeOption in it.typeList }.detailInt("alternateCostGrpId") shouldBe second
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            passUntilResolved()
            assertSoftly {
                tappedLands() shouldBe tapped + 1
                ai.hand.card("Grizzly Bears").name shouldBe "Grizzly Bears"
                human.exile.iid("Unsummon") shouldNotBe bounce
                offers().actionsList.single { it.alternativeGrpId == first }.instanceId shouldBe think
            }
        }
    })

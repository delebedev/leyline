package leyline.match

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.bootstrap.PreviewSchemes
import leyline.bridge.types.SeatId
import leyline.config.ARCHENEMY_COMMANDER
import leyline.config.RuntimeMatchConfig
import leyline.domain.deck.DeckSource
import leyline.game.annotations.AnnotationConstants
import leyline.game.codes.DetailKeys
import leyline.game.mapping.ZoneIds
import leyline.testkit.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.GameVariant
import wotc.mtgo.gre.external.messaging.Messages.Visibility

class ArchenemyCommanderTest :
    FunSpec({
        tags(IntegrationTag)

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
        }

        val heroes = setOf(1, 2, 3)
        val firstDeck = landDeck("Ghalta, Primal Hunger", "Forest")
        val secondDeck = landDeck("Etali, Primal Storm", "Mountain")
        val thirdDeck = landDeck("Sheoldred, Whispering One", "Swamp")
        val bossDeck = landDeck("Isamaru, Hound of Konda", "Plains")
        val sources = listOf(firstDeck, secondDeck, thirdDeck, bossDeck).map(DeckSource::ForgeText)

        fun table(people: Set<Int>) =
            HumanMatchFixture(
                firstDeck,
                secondDeck,
                variant = ARCHENEMY_COMMANDER,
                moreDecks = listOf(thirdDeck, bossDeck),
                people = people,
            )

        test("the preview requires four decks and keeps seat four on AI") {
            val config =
                RuntimeMatchConfig(
                    matchId = "preview",
                    seat1 = sources[0],
                    seat2 = sources[1],
                    additionalAiDecks = sources.drop(2),
                    gameVariant = ARCHENEMY_COMMANDER,
                )
            assertSoftly {
                config.copy(people = heroes).people shouldBe heroes
                shouldThrow<IllegalArgumentException> { config.copy(people = heroes + 4) }
                shouldThrow<IllegalArgumentException> { config.copy(people = emptySet()) }
                shouldThrow<IllegalArgumentException> { config.copy(additionalAiDecks = sources.drop(3)) }
            }
        }

        test("the boss goes first and each hero sees the scheme and plays on the shared turn") {
            table(heroes).use { match ->
                match.keepAll() shouldBe heroes
                val schemeGrpIds = PreviewSchemes.names.map { checkNotNull(TestCardRegistry.repo.findGrpIdByName(it)) }.toSet()
                schemeGrpIds.size shouldBe 20
                match.playUntil({ _, _ -> null }) { _, _ ->
                    match.greHistory(1).any { message ->
                        message.gameStateMessage.annotationsList.any { annotation ->
                            AnnotationType.SyntheticEvent in annotation.typeList &&
                                annotation.detailsList.any {
                                    it.key == DetailKeys.TYPE && it.valueInt32List == listOf(AnnotationConstants.SCHEME_SET_IN_MOTION)
                                }
                        }
                    }
                }

                for (hero in heroes) {
                    val gre = match.greHistory(hero)
                    val states = gre.filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
                    val initial = states.first { it.playersCount == 4 }
                    val firstMulligan = gre.indexOfFirst { it.hasMulliganReq() }
                    val mulligan = gre.take(firstMulligan).last { it.hasGameStateMessage() }.gameStateMessage
                    val rolls = gre.single { it.hasDieRollResultsResp() }.dieRollResultsResp.playerDieRollsList
                    assertSoftly {
                        rolls.maxBy { it.rollValue }.systemSeatId shouldBe 4
                        mulligan.turnInfo.activePlayer shouldBe 4
                        initial.playersList.sortedBy { it.systemSeatNumber }.map { it.lifeTotal } shouldBe listOf(60, 60, 60, 60)
                        initial.teamsList.map { it.playerIdsList } shouldBe listOf(listOf(1, 2, 3), listOf(4))
                        initial.gameInfo.variant shouldBe GameVariant.Archenemy
                        states.first { it.hasTurnInfo() && it.turnInfo.turnNumber == 1 }.turnInfo.activePlayer shouldBe 4
                    }

                    val cue =
                        states.flatMap { it.annotationsList }.single { annotation ->
                            AnnotationType.SyntheticEvent in annotation.typeList &&
                                annotation.detailsList.any {
                                    it.key == DetailKeys.TYPE && it.valueInt32List == listOf(AnnotationConstants.SCHEME_SET_IN_MOTION)
                                }
                        }
                    val schemeId =
                        cue.detailsList
                            .single { it.key == DetailKeys.GRP_ID }
                            .valueInt32List
                            .single()
                    assertSoftly {
                        cue.affectorId shouldBe 4
                        cue.affectedIdsList shouldBe listOf(4)
                        (schemeId in schemeGrpIds) shouldBe true
                    }
                    val shown = states.flatMap { it.gameObjectsList }.filter { it.grpId in schemeGrpIds }
                    shown.map { it.grpId }.toSet() shouldBe setOf(schemeId)
                    withClue("Scheme objects visible to hero $hero: $shown") {
                        shown.any {
                            it.ownerSeatId == 4 &&
                                it.visibility == Visibility.Public &&
                                it.zoneId == ZoneIds.COMMAND &&
                                CardType.Scheme in it.cardTypesList
                        } shouldBe true
                    }
                    val view = match.view(hero)
                    for (owner in 1..4) {
                        val hand = view.zones.getValue(ZoneIds.handOf(owner)).objectInstanceIdsList
                        val known = hand.count { (view.objects[it]?.grpId ?: 0) > 0 }
                        known shouldBe if (owner in heroes) hand.size else 0
                    }
                }
                val boss = checkNotNull(match.bridge.getPlayer(SeatId(4)))
                boss
                    .getZone(ZoneType.SchemeDeck)
                    .cards
                    .map { it.name }
                    .toSet()
                    .size shouldBe 19

                val played = mutableSetOf<Int>()
                val (viewer, _) =
                    match.playUntil(
                        play = { seat, actions ->
                            actions
                                .firstOrNull { it.actionType == ActionType.Play_add3 && match.turn() == 2 && seat !in played }
                                ?.also { played.add(seat) }
                        },
                        stop = { _, _ -> played == heroes },
                    )
                val view = match.view(viewer)
                val landOwners =
                    view.zones
                        .getValue(ZoneIds.BATTLEFIELD)
                        .objectInstanceIdsList
                        .mapNotNull(view.objects::get)
                        .filter { CardType.Land_a80b in it.cardTypesList && it.ownerSeatId in heroes }
                        .map { it.ownerSeatId }
                        .sorted()
                landOwners shouldBe heroes.sorted()
            }
        }

        test("one person can keep and concede with two AI heroes on the same team") {
            table(setOf(1)).use { match ->
                match.keepAll() shouldBe setOf(1)
                match.awaitGre { it.hasActionsAvailableReq() }
                match.concede(1)
                match.awaitAllCompleted()
                match.completedOutcomes() shouldBe mapOf(1 to 2)
            }
        }
    })

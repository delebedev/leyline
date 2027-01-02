package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.bridge.handoff.PromptOptionGap
import leyline.bridge.types.SeatId
import leyline.game.codes.DetailKeys
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.detailString
import leyline.testkit.gameStateMessages
import leyline.testkit.promptOptionGaps
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.StaticList
import wotc.mtgo.gre.external.messaging.Messages.SubType

class RememberedTypeChoiceTest :
    SessionTest({
        data class Choice(
            val card: String,
            val domain: StaticList,
            val value: Int,
            val linkCategory: Int,
        )

        val cardTypeCategory = 5
        val subtypeCategory = 6
        val rememberedChoiceLink = 3

        // protocol: ChoiceResult.card-type-domain, LinkInfo.card-type-shape, LinkInfo.subtype-shape
        for (choice in listOf(
            Choice("Serra's Emissary", StaticList.CardTypes, CardType.Creature.number, cardTypeCategory),
            Choice("Roaming Throne", StaticList.SubTypes, SubType.Goblin.number, subtypeCategory),
        )) {
            val (card, domain, value) = choice
            val removal = "Day of Judgment"
            session(
                "$card publishes its entry choice to both seats and retires the link when destroyed",
                fullControl = true,
                allowPromptOptionGaps = domain == StaticList.SubTypes,
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=$card;$removal
                    humanbattlefield=${List(11) { "Plains" }.joinToString(";")}
                    humanlibrary=Plains
                    ailibrary=Forest
                    """.trimIndent(),
            ) {
                val repo = bridge.cardRepository
                val grpId = checkNotNull(repo.findGrpIdByName(card))
                val choosingAbility =
                    checkNotNull(repo.findByGrpId(grpId)).abilityIds.map { it.first }.single {
                        repo.findAbilityLocalization(it)?.declaration?.startsWith("ETBReplacement:") == true
                    }

                val opponent = SeatId(2)
                // The puzzle connects only the chooser; register a separate opponent feed.
                bridge.cutCoordinator.registerViewer(opponent)
                val prompt = castSpellUntilSelectNReq(card)
                prompt.staticList shouldBe domain
                prompt.idsList shouldContain value
                respondToSelectN(listOf(value))
                passUntilResolved()
                if (domain == StaticList.SubTypes) {
                    bridge.promptOptionGaps().map { it.gap }.toSet() shouldBe setOf(PromptOptionGap.UnmappedValue)
                }
                val source = human.battlefield.iid(card)
                val feeds = listOf(allMessages.toList(), bridge.cutCoordinator.drain(opponent).flatten())
                val links =
                    feeds.mapIndexed { index, messages ->
                        val seat = index + 1
                        withClue("seat $seat") {
                            val states = messages.gameStateMessages()
                            val birth =
                                states.single { gsm ->
                                    gsm.annotationsList.any { AnnotationType.ChoiceResult in it.typeList && it.affectorId == source }
                                }
                            val result =
                                birth.annotationsList.single {
                                    AnnotationType.ChoiceResult in it.typeList &&
                                        it.affectorId == source
                                }
                            assertSoftly {
                                result.affectedIdsList shouldBe listOf(1)
                                result.detailInt(DetailKeys.CHOICE_DOMAIN) shouldBe domain.number
                                result.detailInt(DetailKeys.CHOICE_VALUE) shouldBe value
                                states.flatMap { it.persistentAnnotationsList }.none { AnnotationType.ChoiceResult in it.typeList } shouldBe
                                    true
                            }
                            val link =
                                checkNotNull(
                                    birth.persistentAnnotationsList.singleOrNull {
                                        AnnotationType.LinkInfo in it.typeList && it.affectorId == source
                                    },
                                ) { "No unique remembered type LinkInfo in seat $seat's ChoiceResult GSM" }
                            assertSoftly {
                                link.detailInt(DetailKeys.LINK_TYPE) shouldBe rememberedChoiceLink
                                link.detailString(DetailKeys.CHOOSE_LINK_TYPE) shouldBe "Type"
                                link.detailInt(DetailKeys.SOURCE_ABILITY_GRPID) shouldBe choosingAbility
                                link.affectedIdsList shouldBe listOf(choice.linkCategory, value)
                                states.none { link.id in it.diffDeletedPersistentAnnotationIdsList } shouldBe true
                            }
                            link
                        }
                    }

                val removalStart = messageSnapshot()
                castSpellByName(removal) shouldBe true
                passUntilResolved()
                val destination = human.graveyard.iid(card)
                val afterRemoval = listOf(messagesSince(removalStart), bridge.cutCoordinator.drain(opponent).flatten())
                for ((index, messages) in afterRemoval.withIndex()) {
                    withClue("seat ${index + 1}") {
                        val states = messages.gameStateMessages()
                        val departure =
                            states.single { gsm ->
                                gsm.annotationsList.any {
                                    AnnotationType.ZoneTransfer_af5a in it.typeList &&
                                        it.detailInt(DetailKeys.ZONE_SRC) == ZoneIds.BATTLEFIELD &&
                                        destination in it.affectedIdsList
                                }
                            }
                        departure.diffDeletedPersistentAnnotationIdsList shouldContain links[index].id
                        states.flatMap { it.persistentAnnotationsList }.none {
                            AnnotationType.LinkInfo in it.typeList && it.affectorId == destination
                        } shouldBe true
                    }
                }
            }
        }
    })

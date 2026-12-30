package leyline.session.actions

import forge.card.mana.ManaAtom
import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.handoff.PlayerAction
import leyline.game.codes.DetailKeys
import leyline.game.mapping.ActionMapper
import leyline.game.mapping.ZoneIds
import leyline.game.snapshot.GsmSnapshot
import leyline.testkit.FixturePinned
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.allGameObjects
import leyline.testkit.annotationsOfType
import leyline.testkit.deletedPersistentAnnotationIds
import leyline.testkit.detailInt
import leyline.testkit.gameStateMessages
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.AutoPassOption
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.SettingsMessage

/**
 * Session-tier activated ability tests — full MatchSession round-trip.
 *
 * Board-level action field tests live in [ActivatedAbilityTest] (BoardTest).
 */
@FixturePinned
class ActivatedAbilityInteractionTest :
    SessionTest({
        session(
            "the player activating an opponent's Samite Sanctuary controls its ability before and after targeting",
            forgeCatalog = true,
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Forest;Forest;Grizzly Bears
                aibattlefield=Samite Sanctuary
                humanlibrary=Forest;Forest
                ailibrary=Swamp;Swamp
            """,
        ) {
            val source = ai.battlefield.iid("Samite Sanctuary")
            val offer =
                allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.single {
                    it.instanceId == source && it.actionType == ActionType.Activate_add3
                }
            val asking = after { submitAction(offer) }
            val abilityId = asking.expectOneSelectTargetsReq().sourceId
            val staged = asking.messages.allGameObjects().first { it.instanceId == abilityId }
            assertSoftly {
                staged.type shouldBe GameObjectType.Ability
                staged.parentId shouldBe source
                staged.ownerSeatId shouldBe 2
                staged.controllerSeatId shouldBe 1
            }
            val admitted = after { selectTargets(listOf(human.battlefield.iid("Grizzly Bears"))) }
            val action =
                admitted.messages.annotationsOfType(AnnotationType.UserActionTaken).single {
                    it.detailInt(DetailKeys.ACTION_TYPE) == ActionType.Activate_add3.number
                }
            assertSoftly {
                action.affectedIdsList shouldBe listOf(abilityId)
                action.affectorId shouldBe 1
                accumulator.objects.getValue(abilityId).controllerSeatId shouldBe 1
            }
        }

        for ((label, description) in listOf(
            "plus" to "You gain 3 life and draw a card.",
            "zero" to "Add {C}{C}{C}.",
            "ultimate" to "Search your library for any number of colorless nonland cards",
        )) {
            session(
                "generated loyalty identity selects the $label effect",
                forgeCatalog = true,
                fullControl = true,
                puzzle = """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=40
                    AILife=40
                    humanbattlefield=Ugin, Eye of the Storms|Counters:LOYALTY=11
                    humanhand=Ornithopter
                    humanlibrary=Ornithopter;Plains;Plains;Plains
                    ailibrary=Mountain;Mountain;Mountain
                """,
            ) {
                val ugin = human.battlefield.card("Ugin, Eye of the Storms")
                val repo = bridge.cardRepository
                val data = requireNotNull(repo.findByGrpId(requireNotNull(repo.findGrpIdByName(ugin.name))))
                val expectedId =
                    data.abilityIds
                        .single {
                            repo
                                .findAbilityLocalization(
                                    it.first,
                                )?.text
                                ?.startsWith(description) == true
                        }.first
                val projection = ActionMapper.buildProjectionFromSnapshot(1, GsmSnapshot.capture(game(), bridge, "test", 0), bridge)
                val offers =
                    projection.offers.filter {
                        it.action.instanceId == bridge.instanceId(ugin) &&
                            it.action.actionType == ActionType.Activate_add3
                    }
                val offer = offers.single { it.action.abilityGrpId == expectedId }
                val ability = requireNotNull((offer.command as PlayerAction.ActivateAbility).ability)
                assertSoftly {
                    offers.size shouldBe 3
                    ability.getParam("SpellDescription").startsWith(description) shouldBe true
                    offer.action.uniqueAbilityId shouldBe 50 + data.abilityIds.indexOfFirst { it.first == expectedId }
                }
                submitAction(offer.action)
                if (label == "ultimate") {
                    passUntil(maxPasses = 5) { allMessages.any { it.hasSearchReq() } }.shouldBeTrue()
                    respondToSearch(emptyList())
                    passUntil(maxPasses = 5) { game().stack.isEmpty }.shouldBeTrue()
                    human.graveyard.card(ugin.name)
                } else {
                    assertSoftly {
                        passUntil(maxPasses = 5) { game().stack.isEmpty }.shouldBeTrue()
                        human.life shouldBe if (label == "plus") 43 else 40
                        ugin.getCounters(CounterEnumType.LOYALTY) shouldBe if (label == "plus") 13 else 11
                        if (label == "zero") human.manaPool.count { it.color == ManaAtom.COLORLESS.toByte() } shouldBe 3
                        castSpellByName("Ornithopter").shouldBeTrue()
                        passUntil(maxPasses = 5) { human.isCardInPlay("Ornithopter") }.shouldBeTrue()
                    }
                }
            }
        }

        session(
            "an extra loyalty use remains available after the first of the competing abilities is activated",
            forgeCatalog = true,
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Ugin, Eye of the Storms|Counters:LOYALTY=7;Oath of Teferi
                humanhand=Island
                humanlibrary=Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain
            """,
        ) {
            val uginIid = human.battlefield.iid("Ugin, Eye of the Storms")

            fun offers() =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .filter { it.instanceId == uginIid && it.actionType == ActionType.Activate_add3 }
            val available = allMessages.persistentAnnotationsOfType(AnnotationType.LoyaltyActivationsRemaining).single()
            available.detailInt(DetailKeys.ACTIVATIONS_REMAINING) shouldBe 2
            val choices = offers()
            choices.size shouldBe 2

            val firstUseStart = messageSnapshot()
            submitAction(choices.first())
            passUntil(maxPasses = 5) { game().stack.isEmpty && offers().isNotEmpty() }.shouldBeTrue()
            val firstUse = messagesSince(firstUseStart)
            val remaining = firstUse.persistentAnnotationsOfType(AnnotationType.LoyaltyActivationsRemaining).single()
            assertSoftly {
                firstUse.deletedPersistentAnnotationIds() shouldContain available.id
                remaining.affectorId shouldBe uginIid
                remaining.detailInt(DetailKeys.ACTIVATIONS_REMAINING) shouldBe 1
                offers().map { it.abilityGrpId } shouldBe choices.map { it.abilityGrpId }
            }

            val secondUseStart = messageSnapshot()
            submitAction(offers().single { it.abilityGrpId == choices.last().abilityGrpId })
            passUntil(maxPasses = 5) { game().stack.isEmpty }.shouldBeTrue()
            assertSoftly {
                messagesSince(secondUseStart).deletedPersistentAnnotationIds() shouldContain remaining.id
                messagesSince(secondUseStart).persistentAnnotationsOfType(AnnotationType.LoyaltyActivationsRemaining).size shouldBe 0
                offers().size shouldBe 0
                human.life shouldBe 23
                human.manaPool.count { it.color == ManaAtom.COLORLESS.toByte() } shouldBe 3
            }
        }

        session(
            "an additional loyalty use restores the row after the original use is spent",
            forgeCatalog = true,
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Ugin, Eye of the Storms|Counters:LOYALTY=7;The Chain Veil;Island;Island;Island;Island
                humanhand=Island
                humanlibrary=Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain
            """,
        ) {
            val uginIid = human.battlefield.iid("Ugin, Eye of the Storms")
            val initial = allMessages.persistentAnnotationsOfType(AnnotationType.LoyaltyActivationsRemaining).single()
            initial.detailInt(DetailKeys.ACTIVATIONS_REMAINING) shouldBe 1

            fun offers() =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .filter { it.instanceId == uginIid && it.actionType == ActionType.Activate_add3 }
            val choices = offers()
            choices.size shouldBe 2
            submitAction(choices.first())
            passUntil(maxPasses = 5) { game().stack.isEmpty }.shouldBeTrue()
            allMessages.deletedPersistentAnnotationIds() shouldContain initial.id

            val grantStart = messageSnapshot()
            activateAbility("The Chain Veil").shouldBeTrue()
            passUntil(maxPasses = 5) { game().stack.isEmpty && offers().isNotEmpty() }.shouldBeTrue()
            val restored = messagesSince(grantStart).persistentAnnotationsOfType(AnnotationType.LoyaltyActivationsRemaining).single()
            assertSoftly {
                restored.id shouldNotBe initial.id
                restored.affectorId shouldBe uginIid
                restored.detailInt(DetailKeys.ACTIVATIONS_REMAINING) shouldBe 1
            }
            val secondChoice = offers().single { it.abilityGrpId == choices.last().abilityGrpId }
            submitAction(secondChoice)
            passUntil(maxPasses = 5) { game().stack.isEmpty }.shouldBeTrue()
            allMessages.deletedPersistentAnnotationIds() shouldContain restored.id
        }

        fun MatchFlowHarness.enableStackAutoResolve() {
            updateSettings(
                SettingsMessage
                    .newBuilder()
                    .setAutoPassOption(AutoPassOption.ResolveMyStackEffects)
                    .build(),
            )
        }

        session(
            "Goblin Fireslinger tap-to-ping deals damage to opponent",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=5

                humanbattlefield=Goblin Fireslinger
                humanlibrary=Mountain
                aibattlefield=Centaur Courser
                ailibrary=Mountain
                """,
        ) {
            assertSoftly {
                phase() shouldBe "MAIN1"
                ai.life shouldBe 5
            }

            // Activate tap ability → wait for SelectTargetsReq before responding
            // (drainSink returns before the engine emits the prompt under load).
            assertSoftly {
                activateAbility("Goblin Fireslinger").shouldBeTrue()
                passUntil(maxPasses = 5) { allMessages.any { it.hasSelectTargetsReq() } }.shouldBeTrue()
            }
            selectTargets(listOf(OPPONENT_SEAT))

            val targetSpec = allMessages.persistentAnnotationsOfType(AnnotationType.TargetSpec).single()
            val stackAbilityIids =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.gameObjectsList }
                    .filter { it.type == GameObjectType.Ability }
                    .map { it.instanceId }
            assertSoftly {
                stackAbilityIids shouldContain targetSpec.affectorId
                targetSpec.affectedIdsList shouldBe listOf(OPPONENT_SEAT)
                allMessages.persistentAnnotationsOfType(AnnotationType.LinkInfo).none {
                    it.affectorId in stackAbilityIids
                } shouldBe true
                passUntil(maxPasses = 10) { ai.life < 5 }.shouldBeTrue()
                ai.life shouldBe 4
                allMessages.deletedPersistentAnnotationIds() shouldContain targetSpec.id
            }
        }

        session(
            "modal activated sacrifice ability asks mode before target and costs",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Goblin Cratermaker;Mountain;Mountain
                humanlibrary=Mountain
                aibattlefield=Centaur Courser
                ailibrary=Mountain
                """,
        ) {
            val slice = after { activateAbility("Goblin Cratermaker").shouldBeTrue() }

            slice.expectNoPayCostsReq()
            slice.expectNoSelectTargetsReq()
            val modalReq =
                slice
                    .expectOneCastingTimeOptionsReq()
                    .castingTimeOptionReqList
                    .single()
                    .modalReq
            modalReq.modalOptionsList.map { it.grpId } shouldBe listOf(121501)
            modalReq.excludedOptionsList.map { it.grpId } shouldBe listOf(121502)
        }

        session(
            "activated Discover links its stack ability to the sacrificed source",
            puzzleFile = "data/puzzles/discover-hidden-courtyard.pzl",
        ) {
            val sourceIid = human.battlefield.iid("Hidden Courtyard")

            enableStackAutoResolve()
            activateAbility("Hidden Courtyard").shouldBeTrue()
            passUntil(maxPasses = 5) {
                allMessages.persistentAnnotationsOfType(AnnotationType.LinkInfo).isNotEmpty()
            }.shouldBeTrue()

            val abilityObjects =
                allMessages
                    .gameStateMessages()
                    .flatMap { it.gameObjectsList }
                    .filter { it.type == GameObjectType.Ability }
                    .distinctBy { it.instanceId }
            val abilityObject =
                abilityObjects.firstOrNull { it.grpId == 169776 }
                    ?: error(
                        "No activated Discover Ability object; projected=" +
                            abilityObjects.map { "iid=${it.instanceId} grp=${it.grpId} source=${it.objectSourceGrpId}" },
                    )
            val linkInfo = allMessages.persistentAnnotationsOfType(AnnotationType.LinkInfo).single()
            assertSoftly {
                abilityObject.objectSourceGrpId shouldBe 87440
                linkInfo.affectorId shouldBe abilityObject.instanceId
                linkInfo.affectedIdsList shouldBe listOf(sourceIid)
                linkInfo.detailInt("LinkType") shouldBe 2
            }

            respondToOptionalAction(accept = true)
            passUntil(maxPasses = 10) {
                human.getZone(ZoneType.Battlefield).cards.any { it.name == "Llanowar Elves" } &&
                    human.getZone(ZoneType.Graveyard).cards.any { it.name == "Hidden Courtyard" }
            }.shouldBeTrue()
            allMessages.deletedPersistentAnnotationIds() shouldContain linkInfo.id
            human.battlefield.card("Llanowar Elves")
            human.graveyard.card("Hidden Courtyard")
            allMessages.persistentAnnotationsOfType(AnnotationType.TriggeringObject).none {
                it.affectorId == abilityObject.instanceId
            } shouldBe true
            abilityObject.zoneId shouldBe ZoneIds.STACK
        }
    })

package leyline.session.zones

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.bridge.coord.acceptSettled
import leyline.bridge.handoff.PromptCallStatus
import leyline.bridge.types.SeatId
import leyline.game.mapping.ZoneIds
import leyline.testkit.FixturePinned
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.annotationsOfType
import leyline.testkit.assertAccumulatorConsistent
import leyline.testkit.assertGsIdChain
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beInHandOf
import leyline.testkit.detailInt
import leyline.testkit.detailString
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.*
import forge.game.zone.ZoneType as ForgeZoneType

/**
 * Discard subsystem — both discard-as-cost (spell additional cost)
 * and cleanup discard (hand size enforcement).
 *
 * Board-level discard annotation tests would go in a BoardTest file.
 */
@FixturePinned
class DiscardInteractionTest :
    SessionTest({

        // --- Discard-as-cost (Mardu Outrider: {1}{B}{B} + discard a card) ---

        val marduState =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=5

            humanhand=Mardu Outrider;Mountain
            humanbattlefield=Swamp;Swamp;Swamp
            humanlibrary=Swamp;Swamp;Swamp;Swamp;Swamp
            ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
            """.trimIndent()

        session("discard-as-cost — SelectNReq proto shape", puzzle = marduState, turns = 10) {
            castSpellByName("Mardu Outrider") shouldBe true

            val req = lastSelectNReq()
            assertSoftly {
                req.context shouldBe SelectionContext.Discard_a163
                req.listType shouldBe SelectionListType.Static
                req.optionContext shouldBe OptionContext.Payment
                // Empty selection declines the optional payment; Forge still requires exactly one card to complete it.
                req.minSel shouldBe 0
                req.maxSel shouldBe 1
                req.idsList shouldHaveSize 1
            }
        }

        session("discard-as-cost — spell resolves after responding", puzzle = marduState, turns = 10) {
            castSpellByName("Mardu Outrider") shouldBe true
            val req = lastSelectNReq()
            val mountainId = findInstanceId(req.idsList, "Mountain")
            respondToSelectN(listOf(mountainId))
            passPriority()

            assertSoftly {
                // Outrider on battlefield
                val outriders =
                    human
                        .getZone(ForgeZoneType.Battlefield)
                        .cards
                        .filter { it.name == "Mardu Outrider" }
                outriders shouldHaveSize 1
                outriders.first().netPower shouldBe 5
                outriders.first().netToughness shouldBe 5

                // Discarded Mountain in graveyard — exactly one
                human
                    .getZone(ForgeZoneType.Graveyard)
                    .cards
                    .filter { it.name == "Mountain" } shouldHaveSize 1

                // Original hand cards consumed (runtime continuation may already have
                // carried the game into the next turn's draw step, adding library cards)
                human
                    .getZone(ForgeZoneType.Hand)
                    .cards
                    .filter { it.name == "Mardu Outrider" || it.name == "Mountain" } shouldHaveSize 0

                assertAccumulatorConsistent("after mandatory discard cost")
                assertGsIdChain(allMessages, context = "mandatory discard cost flow")
            }
        }

        session("discard-as-cost — empty controller answer cancels exact payment", puzzle = marduState, turns = 2) {
            castSpellByName("Mardu Outrider") shouldBe true
            val pending =
                bridge.cutCoordinator.cardSelect
                    .current()
                    .shouldNotBeNull()
            pending.kind shouldBe leyline.bridge.handoff.CardSelectKind.Discard
            bridge.cutCoordinator.acceptSettled(leyline.testkit.selectNResp(emptyList()), pending.gameStateId) shouldBe true
            bridge.awaitPriority()

            assertSoftly {
                human
                    .getZone(ForgeZoneType.Hand)
                    .cards
                    .map { it.name }
                    .toSet() shouldBe
                    setOf("Mardu Outrider", "Mountain")
                human.getZone(ForgeZoneType.Graveyard).cards shouldHaveSize 0
                game().stack.isEmpty shouldBe true
            }
        }

        session(
            "targeted reveal discard emits SelectNReq",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Duress
                humanbattlefield=Swamp
                humanlibrary=Swamp;Swamp;Swamp;Swamp;Swamp
                aihand=Divination;Walking Corpse;Swamp
                ailibrary=Island;Island;Island;Island;Island
                """,
            turns = 10,
        ) {
            castSpellUntilSelectTargetsReq("Duress")
            val choiceStart = messageSnapshot()
            selectTargets(listOf(2))
            passUntil(maxPasses = 10) { messagesSince(choiceStart).any { it.hasSelectNReq() } } shouldBe true
            val req = messagesSince(choiceStart).last { it.hasSelectNReq() }.selectNReq
            val divinationId = findInstanceId(req.idsList, "Divination")
            assertSoftly {
                req.context shouldBe SelectionContext.Resolution_a163
                req.minSel shouldBe 1
                req.maxSel shouldBe 1
                req.idsList shouldHaveSize 1
                // every card the prompt addresses must have an object in the chooser's accumulated state
                (req.idsList + req.unfilteredIdsList).forEach { id ->
                    accumulator.objects.containsKey(id) shouldBe true
                }
            }

            val response = after { respondToSelectN(listOf(divinationId)) }

            val discarded =
                ai
                    .getZone(ForgeZoneType.Graveyard)
                    .cards
                    .filter { it.name == "Divination" }
            discarded shouldHaveSize 1
            response.messages.persistentAnnotationsOfType(AnnotationType.DisplayCardUnderCard) shouldHaveSize 0
        }

        session(
            "Duress reveals the whole hand publicly throughout a four-seat choice",
            puzzle =
                """
                [metadata]
                Name:Choose from an opponent's hand
                Players:4
                Goal:Win
                Turns:3

                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=40
                AILife=40
                p2life=40
                p3life=40
                humanhand=Duress
                humanbattlefield=Swamp
                humanlibrary=Swamp;Swamp;Swamp
                aihand=Divination;Walking Corpse;Swamp
                ailibrary=Island;Island;Island
                p2library=Forest;Forest;Forest
                p3library=Mountain;Mountain;Mountain
                """.trimIndent(),
            fullControl = true,
        ) {
            castSpellUntilSelectTargetsReq("Duress")
            selectTargets(listOf(2))
            passUntil(maxPasses = 10) { allMessages.any { it.hasSelectNReq() } } shouldBe true

            fun verifyPublicHand() {
                val proxies = accumulator.objects.values.filter { it.type == GameObjectType.RevealedCard }
                assertSoftly {
                    proxies shouldHaveSize 3
                    proxies.forEach { it.visibility shouldBe Visibility.Public }
                    accumulator.zones.getValue(ZoneIds.P2_HAND).visibility shouldBe Visibility.Public
                }
            }
            verifyPublicHand()
            publishFullState()
            verifyPublicHand()
        }

        session(
            "targeted reveal with no matching cards emits an empty SelectNReq and resumes",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Duress
                humanbattlefield=Swamp
                humanlibrary=Swamp;Swamp;Swamp;Swamp;Swamp
                aihand=Walking Corpse;Swamp
                ailibrary=Island;Island;Island;Island;Island
                """,
            turns = 10,
        ) {
            castSpellUntilSelectTargetsReq("Duress")
            val choiceStart = messageSnapshot()
            selectTargets(listOf(2))
            passUntil(maxPasses = 10) { messagesSince(choiceStart).any { it.hasSelectNReq() } } shouldBe true
            val req = messagesSince(choiceStart).last { it.hasSelectNReq() }.selectNReq
            assertSoftly {
                req.context shouldBe SelectionContext.Resolution_a163
                req.minSel shouldBe 0
                req.maxSel shouldBe 0
                req.idsList shouldHaveSize 0
                req.unfilteredIdsList shouldHaveSize 2
            }

            respondToSelectN(emptyList())

            assertSoftly {
                ai.getZone(ForgeZoneType.Hand).cards shouldHaveSize 2
                ai.getZone(ForgeZoneType.Graveyard).cards shouldHaveSize 0
                game().stack.isEmpty shouldBe true
                bridge
                    .promptBridge(SeatId(1))
                    .journal
                    .activeRevealEntry() shouldBe null
                bridge.cutCoordinator.revealChoices
                    .current() shouldBe null
            }
        }

        session(
            "Deep-Cavern Bat reveal exile emits SelectNReq",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Deep-Cavern Bat
                humanbattlefield=Swamp;Swamp
                humanlibrary=Swamp;Swamp;Swamp;Swamp;Swamp
                aihand=Divination;Walking Corpse;Swamp
                ailibrary=Island;Island;Island;Island;Island
                """,
            turns = 10,
        ) {
            val promptStart = messageSnapshot()
            castSpellByName("Deep-Cavern Bat") shouldBe true
            passUntil(maxPasses = 10) { messagesSince(promptStart).any { it.hasSelectTargetsReq() } } shouldBe true
            selectTargets(listOf(2))
            passUntil(maxPasses = 10) { messagesSince(promptStart).any { it.hasSelectNReq() } } shouldBe true

            val choice = messagesSince(promptStart).last { it.hasSelectNReq() }
            val req = choice.selectNReq
            val divinationId = findInstanceId(req.idsList, "Divination")
            assertSoftly {
                req.context shouldBe SelectionContext.Resolution_a163
                req.minSel shouldBe 1
                req.maxSel shouldBe 1
                choice.allowCancel shouldBe AllowCancel.Continue
                choice.prompt.promptId shouldBe 7142
                req.idsList shouldHaveSize 2
                req.unfilteredIdsList shouldHaveSize 3
                req.idsList shouldContain divinationId
            }

            val response = after { respondToSelectN(listOf(divinationId)) }

            val batIds =
                accumulator.objects.values
                    .filter { it.grpId == 87246 }
                    .map { it.instanceId }
            val exiledDivinationId = instanceIdOf("Divination", ai, ForgeZoneType.Exile)
            val underCard = response.messages.persistentAnnotationsOfType(AnnotationType.DisplayCardUnderCard).single()
            assertSoftly {
                batIds shouldContain underCard.affectorId
                underCard.affectedIdsList shouldBe listOf(exiledDivinationId)
            }
        }

        session(
            "the player who looks for Deep-Cavern Bat may exile nothing",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Deep-Cavern Bat
                humanbattlefield=Swamp;Swamp
                humanlibrary=Swamp;Swamp;Swamp
                aihand=Divination;Swamp
                ailibrary=Island;Island;Island
                """,
        ) {
            castSpellByName("Deep-Cavern Bat") shouldBe true
            passUntil(maxPasses = 10) { allMessages.last().hasSelectTargetsReq() } shouldBe true
            selectTargets(listOf(2))
            passUntil(maxPasses = 10) { allMessages.last().hasSelectNReq() } shouldBe true
            val answer = after { respondToSelectN(emptyList()) }
            passUntilResolved()

            assertSoftly {
                answer.messages.count { it.type == GREMessageType.IllegalRequest } shouldBe 0
                bridge.hasPendingNonActionInteraction() shouldBe false
                game().stack.isEmpty shouldBe true
                ai.getZone(ForgeZoneType.Hand).cards.map { it.name } shouldBe listOf("Divination", "Swamp")
            }
        }

        // protocol: ObjectIdChanged.precedes-transfer
        session(
            "revealing and exiling another Deep-Cavern Bat preserves the Bat on the battlefield",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Deep-Cavern Bat
                humanbattlefield=Swamp;Swamp
                humanlibrary=Swamp;Swamp;Swamp;Swamp;Swamp
                aihand=Deep-Cavern Bat;Walking Corpse;Swamp
                ailibrary=Island;Island;Island;Island;Island
                """,
        ) {
            val name = "Deep-Cavern Bat"
            val before = messageSnapshot()
            castSpellByName(name) shouldBe true
            passUntil(maxPasses = 10) { messagesSince(before).any { it.hasSelectTargetsReq() } } shouldBe true
            selectTargets(listOf(2))
            passUntil(maxPasses = 10) { messagesSince(before).any { it.hasSelectNReq() } } shouldBe true

            val source = human.battlefield.iid(name)
            val choices = messagesSince(before).last { it.hasSelectNReq() }.selectNReq
            val selected = findInstanceId(choices.idsList, name)
            val result = after { respondToSelectN(listOf(selected)) }.messages
            val exiled = instanceIdOf(name, ai, ForgeZoneType.Exile)
            val transfer = result.annotationsOfType(AnnotationType.ZoneTransfer_af5a).single()
            val rename = result.annotationsOfType(AnnotationType.ObjectIdChanged).single()
            val rows = result.flatMap { it.gameStateMessage.annotationsList }
            val link = result.persistentAnnotationsOfType(AnnotationType.DisplayCardUnderCard).single()
            assertSoftly {
                human.battlefield.iid(name) shouldBe source
                rows.indexOf(rename) shouldBeLessThan rows.indexOf(transfer)
                rename.detailInt("orig_id") shouldBe selected
                rename.detailInt("new_id") shouldBe exiled
                transfer.detailString("category") shouldBe "Exile"
                transfer.affectedIdsList shouldBe listOf(exiled)
                link.affectorId shouldBe source
                link.affectedIdsList shouldBe listOf(exiled)
            }
        }

        // --- Cleanup discard (hand exceeds max hand size) ---

        session(
            "cleanup discard — hand size enforced at end of turn",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Divination;Island;Island;Island;Island;Island;Island
                humanbattlefield=Island;Island;Island
                humanlibrary=Island;Island;Island;Island;Island
                aibattlefield=Centaur Courser
                ailibrary=Island;Island;Island;Island;Island
                """,
            turns = 10,
        ) {
            human.getZone(ForgeZoneType.Hand).size() shouldBe 7

            // Cast Divination (draw 2): hand 7 → 6 (on stack) → resolve → 8
            castSpellByName("Divination") shouldBe true
            // One pass resolves Divination: hand 6 + 2 drawn = 8
            passPriority()
            human.getZone(ForgeZoneType.Hand).size() shouldBe 8

            // Pass through to cleanup and answer the discard prompt explicitly.
            val cleanupStart = messageSnapshot()
            passUntil(maxPasses = 10) {
                messagesSince(cleanupStart).any { it.hasSelectNReq() }
            } shouldBe true

            val req = messagesSince(cleanupStart).last { it.hasSelectNReq() }.selectNReq
            assertSoftly {
                req.context shouldBe SelectionContext.Discard_a163
                req.listType shouldBe SelectionListType.Dynamic
                req.optionContext shouldBe OptionContext.TurnBased
                req.minSel shouldBe 1
                req.maxSel shouldBe 1
                req.idsList shouldHaveSize 8
                req.sourceId shouldBe 0
                req.hasPrompt() shouldBe false
                req.minWeight shouldBe 0
                req.maxWeight shouldBe 0
                val outer = messagesSince(cleanupStart).last { it.hasSelectNReq() }.prompt
                outer.promptId shouldBe 14
                outer.parametersList.single().numberValue shouldBe 1
            }

            val selected = req.idsList.first()
            respondToSelectN(listOf(selected))
            val discardState =
                messagesSince(cleanupStart)
                    .first { message ->
                        message.hasGameStateMessage() &&
                            message.gameStateMessage.annotationsList.any {
                                AnnotationType.ZoneTransfer_af5a in it.typeList &&
                                    it.detailsList.any { detail ->
                                        detail.key == "category" && detail.valueStringList == listOf("Discard")
                                    }
                            }
                    }.gameStateMessage
            val hand = discardState.zonesList.single { it.zoneId == 31 }
            val discarded = discardState.annotationsList.single { AnnotationType.ZoneTransfer_af5a in it.typeList }
            val changed = discardState.annotationsList.single { AnnotationType.ObjectIdChanged in it.typeList }
            val graveyard = discardState.zonesList.single { it.zoneId == 33 }
            assertSoftly {
                hand.objectInstanceIdsList shouldHaveSize 7
                hand.objectInstanceIdsList shouldNotContain selected
                discarded.affectorId shouldBe 0
                changed.detailInt("orig_id") shouldBe selected
                changed.detailInt("new_id") shouldBe discarded.affectedIdsList.single()
                graveyard.objectInstanceIdsList shouldContain discarded.affectedIdsList.single()
            }

            // The discard belongs to the ending turn, ahead of the next turn's announcement.
            // protocol: PhaseOrStepModified.step-order
            passUntil(maxPasses = 10) {
                messagesSince(cleanupStart).any { message ->
                    message.gameStateMessage.annotationsList.any { AnnotationType.NewTurnStarted in it.typeList }
                }
            } shouldBe true
            val cleanupFrames = messagesSince(cleanupStart).filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
            val turnStart = cleanupFrames.first { gsm -> gsm.annotationsList.any { AnnotationType.NewTurnStarted in it.typeList } }
            assertSoftly {
                cleanupFrames.indexOf(discardState) shouldBeLessThan cleanupFrames.indexOf(turnStart)
                turnStart.turnInfo.activePlayer shouldBe 2
            }

            // Cleanup enforced 8 → 7; runtime continuation may then carry into the next
            // turn's draw step (7 + 1 drawn). Either depth is legitimate —
            // the enforcement itself is proven by the graveyard count below.
            assertSoftly {
                human.getZone(ForgeZoneType.Hand).size() shouldBeInRange 7..8
                // Divination (resolved) + 1 discarded card
                human.getZone(ForgeZoneType.Graveyard).size() shouldBe 2
            }

            // Verify the discard prompt was answered via the bridge
            val discardPrompts =
                bridge
                    .promptBridge(SeatId(1))
                    .history
                    .filter { it.message.contains("iscard", ignoreCase = true) }
            discardPrompts shouldHaveSize 1
            discardPrompts.first().outcome shouldBe PromptCallStatus.RESPONDED
        }
        // --- Discard unless a card type (Thirst for Discovery: two cards unless a basic land card) ---

        val thirstState =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Island;Island;Island
            humanhand=Thirst for Discovery;Grizzly Bears;Shock;Forest
            humanlibrary=Opt;Opt;Opt;Opt;Opt
            ailibrary=Forest;Forest;Forest;Forest;Forest
            """.trimIndent()
        val refused = listOf("Grizzly Bears")
        // Outcome to (selections the player submits in order, cards that end in the graveyard).
        val thirstAnswers =
            mapOf(
                "discards the basic land card alone" to (listOf(listOf("Forest")) to listOf("Forest")),
                "discards two nonland cards" to (listOf(listOf("Grizzly Bears", "Shock")) to listOf("Grizzly Bears", "Shock")),
                "discards the basic land card after one nonland card alone is refused" to
                    (listOf(refused, listOf("Forest")) to listOf("Forest")),
                "discards the basic land card itself after five refused selections" to (List(5) { refused } to listOf("Forest")),
            )
        // protocol: SelectNReq.discard-unless-type, SelectNReq.discard-unless-type-refused
        for ((outcome, answers) in thirstAnswers) {
            val (selections, discarded) = answers
            session("Thirst for Discovery $outcome", thirstState) {
                val first = castSpellUntilSelectNReq("Thirst for Discovery")
                val hand = human.getZone(ForgeZoneType.Hand).cards.map { bridge.instanceId(it) }
                assertSoftly {
                    first.minSel shouldBe 1
                    first.maxSel shouldBe 2
                    first.idsList shouldContainExactlyInAnyOrder hand
                    first.idsList.first() shouldBe human.hand.iid("Forest")
                }
                for ((index, names) in selections.withIndex()) {
                    respondToSelectN(names.map { human.hand.iid(it) })
                    if (index < selections.lastIndex) {
                        allMessages.count { it.hasSelectNReq() } shouldBe index + 2
                        "Grizzly Bears" should beInHandOf(human)
                    }
                }
                passUntilResolved()
                assertSoftly {
                    allMessages.count { it.hasSelectNReq() } shouldBe selections.size
                    discarded.forEach { it should beInGraveyardOf(human) }
                    listOf("Grizzly Bears", "Shock", "Forest").filterNot(discarded::contains).forEach { it should beInHandOf(human) }
                    game().stackZone.size() shouldBe 0
                }
            }
        }
    })

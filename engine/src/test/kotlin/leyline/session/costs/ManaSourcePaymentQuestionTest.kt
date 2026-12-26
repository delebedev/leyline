package leyline.session.costs

import forge.card.MagicColor
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import leyline.bridge.types.StaticChoiceIds
import leyline.config.MatchTimers
import leyline.game.data.ForgeCardRepository
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.tooling.headless.cancelActionReq
import leyline.tooling.headless.performAction
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/**
 * A mana source activated during a payment can ask its player something: here Fertile Ground's color.
 * The question has to reach the player while the payment stays open.
 */
class ManaSourcePaymentQuestionTest :
    SessionTest({
        fun board(
            battlefield: String,
            hand: String = "Memnite",
        ) = """
            [metadata]
            Name:Mana source question
            Goal:Survive
            Turns:5
            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            removesummoningsickness=true
            humanhand=$hand
            humanbattlefield=$battlefield
            humanlibrary=Island;Island;Island
            ailibrary=Island;Island;Island
            """.trimIndent()

        val enchanted = board("Mentor of the Meek;Forest|Id:7;Fertile Ground|AttachedTo:7")

        fun MatchFlowHarness.payments() = allMessages.filter { it.hasPayCostsReq() }

        fun MatchFlowHarness.castForPayment(spell: String = "Memnite") {
            holdNextOptionalAction()
            castSpellByName(spell).shouldBeTrue()
            passUntil(maxPasses = 10) { hasOptionalPayment() }.shouldBeTrue()
        }

        fun MatchFlowHarness.offer(land: String): Action {
            val instanceId = human.battlefield.iid(land)
            return payments()
                .last()
                .payCostsReq.paymentActions.actionsList
                .single { it.instanceId == instanceId }
        }

        fun MatchFlowHarness.tap(land: String): ClientToGREMessage {
            val prompt = payments().last()
            val action = offer(land)
            return performAction { mergeFrom(action) }
                .toBuilder()
                .setGameStateId(prompt.gameStateId)
                .setRespId(prompt.msgId)
                .build()
        }

        fun color(mask: Byte) = checkNotNull(StaticChoiceIds.colorIdForMask(mask))

        fun MatchFlowHarness.tapped() =
            human
                .getZone(ZoneType.Battlefield)
                .cards
                .filter { it.isTapped }
                .map { it.name }

        session(
            "the chosen color of a mana trigger pays, and the payment goes on",
            puzzle = board("Electropotence;Forest|Id:7;Fertile Ground|AttachedTo:7;Island"),
        ) {
            holdNextOptionalAction()
            castSpellByName("Memnite").shouldBeTrue()
            passUntil(maxPasses = 10) { allMessages.any { it.hasSelectTargetsReq() } }.shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))
            passUntil(maxPasses = 10) { hasOptionalPayment() }.shouldBeTrue()
            respondToActivateMana(offer("Forest"))
            val before = payments().size
            respondToSelectN(listOf(color(MagicColor.RED)))
            assertSoftly {
                payments().size shouldBe before + 1
                // {2}{R} with the green and the chosen red paid leaves one generic.
                payments()
                    .last()
                    .payCostsReq.manaCostList
                    .sumOf { it.count } shouldBe 1
                human.manaPool.totalMana() shouldBe 2
                human.manaPool.getAmountOfColor(MagicColor.RED) shouldBe 1
            }
            respondToActivateMana(offer("Island"))
            passUntilResolved()
            assertSoftly {
                ai.life shouldBe 19
                human.manaPool.totalMana() shouldBe 0
            }
        }

        // Auto-pay runs under Forge's automatic payer, which takes the color itself.
        session("auto-pay takes the color of a mana trigger itself and finishes", puzzle = enchanted) {
            castForPayment()
            respondToAutoTap()
            assertSoftly {
                allMessages.none { it.hasSelectNReq() }.shouldBeTrue()
                tapped() shouldContainExactly listOf("Forest")
                human.manaPool.totalMana() shouldBe 1
                bridge.cutCoordinator
                    .promptRuntimes(seatId)
                    .manaSourcePayments
                    .current() shouldBe null
            }
        }

        session("a second click of the same tap is refused and pays nothing twice", puzzle = board("Electropotence;Forest;Island;Island")) {
            holdNextOptionalAction()
            castSpellByName("Memnite").shouldBeTrue()
            passUntil(maxPasses = 10) { allMessages.any { it.hasSelectTargetsReq() } }.shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))
            passUntil(maxPasses = 10) { hasOptionalPayment() }.shouldBeTrue()
            val tap = tap("Forest")
            send(tap)
            send(tap)
            drainSink()
            assertSoftly {
                allMessages.count { it.hasIllegalRequestMessage() } shouldBe 1
                payments().size shouldBe 2
                human.manaPool.totalMana() shouldBe 1
                tapped() shouldContainExactly listOf("Forest")
            }
            respondToActivateMana(offer("Island"))
            human.manaPool.totalMana() shouldBe 2
        }

        session(
            "a mana source's mandatory choice of player cannot be cancelled during a payment",
            puzzle = board("Mentor of the Meek;Spectral Searchlight"),
        ) {
            castForPayment()
            send(tap("Spectral Searchlight"))
            drainSink()
            val question = allMessages.last { it.hasSelectTargetsReq() }
            question.allowCancel shouldBe AllowCancel.No_a526

            // A refused cancel publishes nothing, so send it without waiting for a reply.
            send(cancelActionReq().toBuilder().setGameStateId(question.gameStateId).build())
            drainSink()
            allMessages.count { it.hasSelectTargetsReq() && it.msgId > question.msgId } shouldBe 0

            selectTargets(listOf(1))
            respondToSelectN(listOf(color(MagicColor.BLUE)))
            passUntilResolved()
            assertSoftly {
                tapped() shouldContainExactly listOf("Spectral Searchlight")
                human.manaPool.totalMana() shouldBe 0
            }
        }

        session("a repeated tap and Cancel do nothing while the question is open", puzzle = enchanted) {
            castForPayment()
            val tap = tap("Forest")
            send(tap)
            drainSink()
            val question = allMessages.last { it.hasSelectNReq() }
            send(tap)
            send(cancelActionReq().toBuilder().setGameStateId(question.gameStateId).build())
            drainSink()
            assertSoftly {
                allMessages.count { it.hasIllegalRequestMessage() } shouldBe 1
                allMessages.count { it.hasSelectNReq() } shouldBe 1
                payments().size shouldBe 1
            }
            respondToSelectN(listOf(color(MagicColor.BLUE)))
            passUntilResolved()
            human.manaPool.totalMana() shouldBe 1
        }

        session("a repeated tap before the activation publishes anything is dropped", puzzle = board("Mentor of the Meek;Forest;Island")) {
            // A payment of {1} would finish on the first tap, so the reissue is that of the refused second one.
            castForPayment()
            val release = CountDownLatch(1)
            val payment =
                bridge.cutCoordinator
                    .promptRuntimes(seatId)
                    .manaSourcePayments
            payment.beforeActivation = { release.await(10, TimeUnit.SECONDS) }
            val tap = tap("Forest")
            val wait = bridge.priorityWaitMs
            bridge.priorityWaitMs = 200
            send(tap)
            send(tap)
            payment.beforeActivation = null
            bridge.priorityWaitMs = wait
            release.countDown()
            passUntilResolved()
            assertSoftly {
                tapped() shouldContainExactly listOf("Forest")
                payments().size shouldBe 1
                human.manaPool.totalMana() shouldBe 0
            }
        }

        session("an activation the game refuses brings the payment back", puzzle = enchanted) {
            castForPayment()
            val forest = human.battlefield.card("Forest")
            val tap = offer("Forest")
            forest.isTapped = true
            respondToActivateMana(tap)
            assertSoftly {
                payments().size shouldBe 2
                human.manaPool.totalMana() shouldBe 0
            }
        }

        for (broken in listOf("activation", "publication")) {
            session("a failing $broken ends the wait", puzzle = board("Mentor of the Meek;Forest;Island")) {
                castForPayment()
                val payment =
                    bridge.cutCoordinator
                        .promptRuntimes(seatId)
                        .manaSourcePayments
                val tap = tap("Forest")
                if (broken == "activation") {
                    payment.beforeActivation = { error("activation refused") }
                } else {
                    payment.beforeInstall = { error("publication refused") }
                }
                val asked = System.nanoTime()
                runCatching { send(tap) }
                assertSoftly {
                    System.nanoTime() - asked shouldBeLessThan TimeUnit.SECONDS.toNanos(5)
                    payment.current() shouldBe null
                }
            }
        }

        session("conceding while the question is open ends the game", puzzle = enchanted, timeout = 60.seconds) {
            castForPayment()
            respondToActivateMana(offer("Forest"))
            allMessages.any { it.hasSelectNReq() }.shouldBeTrue()
            concede()
            isGameOver().shouldBeTrue()
            bridge.cutCoordinator
                .promptRuntimes(seatId)
                .manaSourcePayments
                .current() shouldBe null
        }

        session("a reconnect while the question is open asks it again", puzzle = enchanted) {
            castForPayment()
            respondToActivateMana(offer("Forest"))
            val asked = allMessages.size
            reconnectLocalSeat()
            val resent = allMessages.drop(asked)
            assertSoftly {
                resent.count { it.hasSelectNReq() } shouldBe 1
                resent.count { it.hasPayCostsReq() } shouldBe 0
            }
            respondToSelectN(listOf(color(MagicColor.BLUE)))
            passUntilResolved()
            human.manaPool.totalMana() shouldBe 1
        }

        // With match clocks on no prompt failsafe ends a wait, so a question that is never delivered never ends.
        test("the question arrives where no failsafe ends the wait") {
            val harness =
                MatchFlowHarness(
                    cardRepositoryOverride = ForgeCardRepository.open(),
                    engineSettings = MatchFlowHarness.headlessEngineSettings().copy(timer = MatchTimers.Inactivity),
                )
            var failure: Throwable? = null
            val game =
                thread(isDaemon = true) {
                    runCatching {
                        with(harness) {
                            connect(puzzleText = enchanted)
                            castForPayment()
                            respondToActivateMana(offer("Forest"))
                            respondToSelectN(listOf(color(MagicColor.BLUE)))
                            passUntilResolved()
                            human.manaPool.totalMana() shouldBe 1
                        }
                    }.onFailure { failure = it }
                }
            try {
                game.join(60_000)
                game.isAlive shouldBe false
                failure shouldBe null
            } finally {
                harness.shutdown()
            }
        }
    })

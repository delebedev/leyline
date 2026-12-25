package leyline.bridge.handoff

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.UnitTag
import leyline.bridge.NonInteractiveScope
import leyline.bridge.types.AbilityDefinitionRef
import leyline.bridge.types.AskingAbility
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.PrioritySignal
import leyline.bridge.types.ResolvedAbilityIdentity
import leyline.bridge.types.StackTargetAffectee
import org.slf4j.LoggerFactory
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class InteractivePromptBridgeTest :
    FunSpec({

        tags(UnitTag)

        test("off game-loop prompt defaults immediately") {
            val bridge = InteractivePromptBridge(timeoutMs = null)
            val diagnosticThread = Thread({ }, "game-loop-test")
            val field = InteractivePromptBridge::class.java.getDeclaredField("diagnosticThread")
            field.isAccessible = true
            field.set(bridge, diagnosticThread)

            bridge.requestChoice(
                PromptRequest(
                    promptType = "choose_one",
                    message = "Delve how many cards?",
                    options = listOf("0", "1"),
                    defaultIndex = 1,
                    route = ResolvedPromptRoute.ModalChoice(PromptSemantic.ModalChoice),
                ),
            ) shouldContainExactly listOf(1)

            bridge.history.single().outcome shouldBe PromptCallStatus.NON_GAME_THREAD
        }

        test("prompt inside a non-interactive scope defaults and records the refusal") {
            val bridge = InteractivePromptBridge(timeoutMs = null)

            NonInteractiveScope.quiet {
                bridge.requestChoice(
                    PromptRequest(
                        promptType = "choose_cards",
                        message = "Choose cards to tap",
                        options = listOf("a", "b"),
                        defaultIndex = 0,
                        route = ResolvedPromptRoute.ModalChoice(PromptSemantic.ModalChoice),
                    ),
                )
            } shouldContainExactly listOf(0)

            bridge.history.single().outcome shouldBe PromptCallStatus.NON_INTERACTIVE_SCOPE
        }

        test("zero-timeout bridge defaults a routed prompt and records the default") {
            val bridge = InteractivePromptBridge(timeoutMs = 0)

            bridge.requestChoice(
                PromptRequest(
                    promptType = "choose_one",
                    message = "Delve how many cards?",
                    options = listOf("0", "1"),
                    defaultIndex = 1,
                    route = ResolvedPromptRoute.ModalChoice(PromptSemantic.ModalChoice),
                ),
            ) shouldContainExactly listOf(1)

            assertSoftly {
                bridge.history.single().outcome shouldBe PromptCallStatus.DEFAULTED_POLICY
                bridge.history.single().result shouldContainExactly listOf(1)
                bridge.defaultHistory.single().message shouldBe "Delve how many cards?"
            }
        }

        test("zero-timeout bridge defaults a card selection and records the default") {
            val bridge = InteractivePromptBridge(timeoutMs = 0)
            val request =
                PromptRequest(
                    promptType = "choose_cards",
                    message = "Discard any number of cards",
                    options = emptyList(),
                    min = 0,
                    max = 2,
                    route = ResolvedPromptRoute.CardSelect(CardSelectPromptRoute(PromptSemantic.Generic, CardSelectKind.Discard)),
                )

            bridge.requestCardSelect(request, emptyList()).optionIndices shouldContainExactly emptyList()

            assertSoftly {
                bridge.history.single().outcome shouldBe PromptCallStatus.DEFAULTED_POLICY
                bridge.defaultHistory.single().message shouldBe "Discard any number of cards"
            }
        }

        test("bridge without a payment runtime defaults a counter gathering and records the default") {
            val bridge = InteractivePromptBridge(timeoutMs = 0)
            val window =
                GatherCountersWindowInput(
                    PayCostsPromptSourceInput.StackAbility(
                        forgeAbilityId = 1,
                        sourceForgeCardId = ForgeCardId(2),
                        abilityIdentity = ResolvedAbilityIdentity(AbilityDefinitionRef.SpellAbility(3), abilityGrpId = 4),
                        targetForgeCardIds = emptyList(),
                    ),
                    sources = emptyList(),
                    amountToGather = 2,
                    counterType = GatherCounterType.P1P1,
                )

            bridge.requestGatherCounters(window, emptyList()).isEmpty shouldBe true

            assertSoftly {
                bridge.history.single().outcome shouldBe PromptCallStatus.DEFAULTED_POLICY
                bridge.defaultHistory.single().promptType shouldBe "gatherCounters"
            }
        }

        test("strict bridge throws on a prompt inside a non-interactive scope") {
            val bridge = InteractivePromptBridge(timeoutMs = null, strict = true)

            shouldThrow<StrictPromptRefusalException> {
                NonInteractiveScope.bestEffort {
                    bridge.requestChoice(
                        PromptRequest(
                            promptType = "choose_one",
                            message = "?",
                            options = listOf("a"),
                            route = ResolvedPromptRoute.ModalChoice(PromptSemantic.ModalChoice),
                        ),
                    )
                }
            }
        }

        test("strict bridge throws on an off game-loop prompt") {
            val bridge = InteractivePromptBridge(timeoutMs = null, strict = true)
            val diagnosticThread = Thread({ }, "game-loop-test")
            val field = InteractivePromptBridge::class.java.getDeclaredField("diagnosticThread")
            field.isAccessible = true
            field.set(bridge, diagnosticThread)

            shouldThrow<StrictPromptRefusalException> {
                bridge.requestChoice(
                    PromptRequest(
                        promptType = "choose_one",
                        message = "?",
                        options = listOf("a"),
                        route = ResolvedPromptRoute.ModalChoice(PromptSemantic.ModalChoice),
                    ),
                )
            }
        }

        test("AutoResolve defaults synchronously without publishing and preserves prompt scheduling") {
            val signal = PrioritySignal()
            val bridge = InteractivePromptBridge(timeoutMs = null, prioritySignal = signal, strict = true)
            val diagnosticThread = Thread({ }, "different-game-loop")
            val field = InteractivePromptBridge::class.java.getDeclaredField("diagnosticThread")
            field.isAccessible = true
            field.set(bridge, diagnosticThread)

            val result =
                bridge.requestChoice(
                    PromptRequest(
                        promptType = "choose_one",
                        message = "Default this policy choice",
                        options = listOf("first", "second"),
                        defaultIndex = 1,
                    ),
                )

            assertSoftly {
                result shouldContainExactly listOf(1)
                bridge.history.single().outcome shouldBe PromptCallStatus.DEFAULTED_POLICY
                signal.consumePromptResolved() shouldBe true
            }
        }

        test("an unnamed generic choice is asked as labels over the options that are not section headers") {
            val asked = mutableListOf<PromptRequest>()
            val bridge = InteractivePromptBridge(timeoutMs = null)
            bridge.runtimeBindings =
                PromptRuntimeBindings(
                    staticChoice =
                        object : StaticChoiceInteractionRuntime {
                            override fun shownOptions(request: PromptRequest): List<Int> = request.options.indices.toList()

                            override fun awaitSelection(
                                request: PromptRequest,
                                timeoutMs: Long?,
                            ): List<Int> = listOf(1).also { asked += request }

                            override fun retireUnchosen(trigger: AskingAbility.BeingPutOnStack) = error("no trigger is being placed")
                        },
                )

            val result =
                bridge.requestChoice(
                    PromptRequest(
                        promptType = "choose_one",
                        message = "Choose one",
                        options = listOf("--GROUP:--", "first", "second"),
                    ),
                )

            assertSoftly {
                result shouldContainExactly listOf(2)
                asked.single().options shouldContainExactly listOf("first", "second")
                asked.single().staticOptionIds shouldContainExactly listOf(1, 2)
                bridge.defaultHistory shouldBe emptyList()
            }
        }

        test("an unnamed generic choice with one shown option is answered under its named rule") {
            val bridge = InteractivePromptBridge(timeoutMs = null)

            val result =
                bridge.requestChoice(
                    PromptRequest(
                        promptType = "choose_one",
                        message = "Choose one",
                        options = listOf("--GROUP:--", "only"),
                    ),
                )

            assertSoftly {
                result shouldContainExactly listOf(1)
                (bridge.history.single().route as ResolvedPromptRoute.AutoResolve).rule shouldBe
                    AutomaticAnswerRule.SingleLegalOption
            }
        }

        test("observed pending target consumption preserves a later equal target") {
            val bridge = InteractivePromptBridge(timeoutMs = null)
            val target =
                InteractivePromptBridge.PendingTarget(
                    spellForgeCardId = 1,
                    spellName = "Murder",
                    index = 1,
                    affectorInstanceIdAtRecord = 10,
                    affectees = listOf(StackTargetAffectee(cardId = 2)),
                )
            bridge.addPendingTargetSpec(target)
            val observed = bridge.snapshotPendingTargetSpecEntries().single()
            bridge.addPendingTargetSpec(target)

            bridge.consumePendingTargetSpecEntries(listOf(observed))

            bridge.snapshotPendingTargetSpecs() shouldContainExactly listOf(target)
        }

        test("a stopped bridge ends its engine thread at the next answer it records, and a repeated gap logs once") {
            val bridge = InteractivePromptBridge(timeoutMs = null)
            val request =
                PromptRequest(
                    promptType = "choose_cards",
                    message = "Choose cards (Land)",
                    options = listOf("Island"),
                    route = ResolvedPromptRoute.ModalChoice(PromptSemantic.Generic),
                )
            val ended = AtomicReference<Throwable?>()
            val recorded = AtomicInteger()
            // An effect that re-asks forever, answered with nothing each time, as a hidden-candidate gap is.
            val engine =
                Thread({
                    try {
                        while (true) {
                            bridge.recordGapAnswer(request, PromptOptionGap.HiddenCandidates, listOf(0), emptyList())
                            recorded.incrementAndGet()
                        }
                    } catch (ex: Throwable) {
                        ended.set(ex)
                    }
                }, "game-loop-test")
            val logger = LoggerFactory.getLogger(PromptHistory::class.java) as Logger
            val warnings = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(warnings)
            try {
                engine.start()
                while (recorded.get() < 3) Thread.onSpinWait()
                bridge.stop(engine)
                engine.join(2_000)
            } finally {
                logger.detachAppender(warnings)
            }

            assertSoftly {
                engine.isAlive shouldBe false
                ended.get().shouldBeInstanceOf<CancellationException>()
                warnings.list.count { it.formattedMessage.startsWith("prompt option gap") } shouldBe 1
                // Any other thread, such as the next game's engine thread, still records.
                bridge.recordOptionGap(request, PromptOptionGap.HiddenCandidates, listOf(0))
            }
        }
    })

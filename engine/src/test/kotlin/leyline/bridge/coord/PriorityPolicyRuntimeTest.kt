package leyline.bridge.coord

import forge.game.phase.PhaseType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.types.AutoPassReason
import leyline.game.mapping.StopTypeMapping
import leyline.testkit.settingsMessage
import leyline.testkit.stop
import wotc.mtgo.gre.external.messaging.Messages.*

class PriorityPolicyRuntimeTest :
    FunSpec({
        tags(UnitTag)
        beforeSpec { GameBootstrap.initializeCardDatabase(quiet = true) }

        fun runtime() = PriorityPolicyRuntime().also { it.installPhaseStops(1, 2) }

        fun PriorityPolicyRuntime.visible(window: PriorityWindowObservation): Boolean =
            (classifyPriorityWindow(window) as? PriorityWindowDecision.Present)?.mode == PriorityWindowMode.Visible

        test("runtime and advertised settings share defaults") {
            assertSoftly {
                val policy = runtime()
                policy.currentSettings() shouldBe PriorityPolicyRuntime.defaultSettings()
                policy.currentSettings().autoPassOption shouldBe AutoPassOption.ResolveMyStackEffects
                policy.enabledPhaseStops(1).containsAll(listOf(PhaseType.MAIN1, PhaseType.MAIN2, PhaseType.COMBAT_BEGIN)).shouldBeTrue()
            }
        }

        test("an empty window without an executable action is skipped") {
            runtime().classifyPriorityWindow(observation()) shouldBe PriorityWindowDecision.Skip(AutoPassReason.SmartPhaseSkip)
        }

        test("default stops decide which empty-stack steps pause on each turn") {
            // protocol: Priority.opponent-turn-cleared-stop
            val ownPauses =
                setOf(
                    PhaseType.MAIN1,
                    PhaseType.COMBAT_BEGIN,
                    PhaseType.COMBAT_DECLARE_ATTACKERS,
                    PhaseType.COMBAT_DECLARE_BLOCKERS,
                    PhaseType.COMBAT_FIRST_STRIKE_DAMAGE,
                    PhaseType.MAIN2,
                )
            val opponentPauses =
                setOf(
                    PhaseType.COMBAT_BEGIN,
                    PhaseType.COMBAT_DECLARE_ATTACKERS,
                    PhaseType.COMBAT_DECLARE_BLOCKERS,
                    PhaseType.COMBAT_FIRST_STRIKE_DAMAGE,
                    PhaseType.END_OF_TURN,
                )
            assertSoftly {
                val policy = runtime()
                for (phase in stopPhases) {
                    policy.visible(observation(own = true, phase = phase, meaningful = true)) shouldBe (phase in ownPauses)
                    policy.visible(observation(own = false, phase = phase, meaningful = true)) shouldBe (phase in opponentPauses)
                    policy.visible(observation(own = true, phase = phase)).shouldBeFalse()
                    policy.visible(observation(own = false, phase = phase)).shouldBeFalse()
                }
            }
        }

        test("spells alone do not pause at the player's own beginning of combat") {
            // protocol: Priority.own-combat-spells-only
            val spells = observation(phase = PhaseType.COMBAT_BEGIN, meaningful = true).copy(onlySpells = true)
            assertSoftly {
                runtime().visible(spells) shouldBe false
                runtime().visible(spells.copy(onlySpells = false)) shouldBe true

                val stopped = runtime()
                stopped.submit(
                    settingsMessage { addTransientStops(stop(StopType.BeginCombatStep, SettingScope.Team_ac6e, SettingStatus.Set)) },
                )
                stopped.visible(spells) shouldBe true

                val fullControl = runtime()
                fullControl.submit(settingsMessage { autoPassOption = AutoPassOption.FullControl })
                fullControl.visible(spells) shouldBe true

                for ((controller, shown) in listOf(1 to false, 2 to true)) {
                    val afterStack = runtime()
                    val onStack = listOf(PriorityStackObject(7, controller))
                    withClue("stack object of player $controller") {
                        afterStack.visible(observation(phase = PhaseType.COMBAT_BEGIN, meaningful = true, stack = onStack)) shouldBe shown
                        afterStack.visible(spells) shouldBe true
                        afterStack.visible(spells) shouldBe true
                        afterStack.visible(spells.copy(turn = spells.turn + 2)) shouldBe false
                    }
                }
            }
        }

        test("opponent-turn stops set and cleared decide opponent-turn windows only") {
            // protocol: Priority.opponent-turn-cleared-stop
            assertSoftly {
                val policy = runtime()
                val cleared = listOf(StopType.EndStep_ad1f, StopType.DeclareBlockersStep)
                val set = listOf(StopType.UpkeepStep, StopType.DrawStep, StopType.PrecombatMainPhase, StopType.CombatDamageStep)
                policy.submit(
                    settingsMessage {
                        cleared.forEach { addStops(stop(it, SettingScope.Opponents, SettingStatus.Clear_a3fe)) }
                        set.forEach { addStops(stop(it, SettingScope.Opponents, SettingStatus.Set)) }
                    },
                )
                for (turn in 2..3) {
                    for (type in set) {
                        val phase = StopTypeMapping.toPhaseType(type)!!
                        policy.visible(observation(turn = turn, own = false, phase = phase, meaningful = true)).shouldBeTrue()
                        policy.visible(observation(turn = turn, own = true, phase = phase, meaningful = true)) shouldBe
                            (phase == PhaseType.MAIN1)
                    }
                    for (type in cleared) {
                        val phase = StopTypeMapping.toPhaseType(type)!!
                        policy.visible(observation(turn = turn, own = false, phase = phase, meaningful = true)).shouldBeFalse()
                        policy.visible(observation(turn = turn, own = true, phase = phase, meaningful = true)) shouldBe
                            (phase == PhaseType.COMBAT_DECLARE_BLOCKERS)
                    }
                }
                val opponentSpell = listOf(PriorityStackObject(7, 2))
                policy
                    .visible(
                        observation(own = false, phase = PhaseType.END_OF_TURN, meaningful = true, stack = opponentSpell),
                    ).shouldBeTrue()
            }
        }

        test("own upkeep pauses only once its stop is set") {
            assertSoftly {
                val policy = runtime()
                policy.visible(observation(phase = PhaseType.UPKEEP, meaningful = true)).shouldBeFalse()
                policy.submit(settingsMessage { addStops(stop(StopType.UpkeepStep, SettingScope.Team_ac6e, SettingStatus.Set)) })
                policy.visible(observation(phase = PhaseType.UPKEEP, meaningful = true)).shouldBeTrue()
                policy.visible(observation(phase = PhaseType.UPKEEP)).shouldBeFalse()
                policy.classifyPriorityWindow(observation(own = false, phase = PhaseType.UPKEEP, meaningful = true)) shouldBe
                    PriorityWindowDecision.Skip(AutoPassReason.SmartPhaseSkip)
            }
        }

        test("own stack passes but new opponent response reopens even during a disabled phase") {
            assertSoftly {
                val policy = runtime()
                val ownSpell = PriorityStackObject(1, 1)
                val response = PriorityStackObject(2, 2)
                policy.visible(observation(phase = PhaseType.UPKEEP, meaningful = true, stack = listOf(ownSpell))).shouldBeFalse()
                policy.visible(observation(phase = PhaseType.UPKEEP, meaningful = true, stack = listOf(response, ownSpell))).shouldBeTrue()
                policy.visible(observation(phase = PhaseType.UPKEEP, stack = listOf(response, ownSpell))).shouldBeFalse()
                policy.classifyPriorityWindow(observation(meaningful = true, stack = listOf(ownSpell))) shouldBe
                    PriorityWindowDecision.Present(PriorityWindowMode.SyncOnly, autoResolve = true)
            }
        }

        test("settings full control overrides empty actions and own stack until cleared") {
            assertSoftly {
                val policy = runtime()
                policy.submit(settingsMessage { autoPassOption = AutoPassOption.FullControl })
                policy.isFullControl().shouldBeTrue()
                policy.visible(observation(phase = PhaseType.DRAW)).shouldBeTrue()
                policy.visible(observation(stack = listOf(PriorityStackObject(1, 1)))).shouldBeTrue()
                policy.submit(settingsMessage { autoPassOption = AutoPassOption.Clear_a465 })
                policy.isFullControl().shouldBeFalse()
                policy.currentSettings().autoPassOption shouldBe AutoPassOption.ResolveMyStackEffects
                policy.visible(observation()).shouldBeFalse()
            }
        }

        test("response No holds exactly one ensuing priority after successful action") {
            assertSoftly {
                val policy = runtime()
                policy.submitAutoPassPriority(AutoPassPriority.No_a099)
                policy.actionCompleted(true)
                policy.visible(observation(stack = listOf(PriorityStackObject(1, 1)))).shouldBeTrue()
                policy.visible(observation(stack = listOf(PriorityStackObject(1, 1)))).shouldBeFalse()
                policy.isFullControl().shouldBeFalse()
                policy.submitAutoPassPriority(AutoPassPriority.No_a099)
                policy.actionCompleted(false)
                policy.visible(observation()).shouldBeFalse()
                policy.currentSettings().autoPassOption shouldBe AutoPassOption.ResolveMyStackEffects
            }
        }

        test("a smart stop protects a mana-only play until disabled without changing normal stops") {
            val policy = runtime()
            val window = observation(own = false, phase = PhaseType.COMBAT_DECLARE_BLOCKERS).copy(smartStop = SmartStop.SACRIFICE_BLOCKER)
            assertSoftly {
                policy.visible(window) shouldBe true
                policy.submit(settingsMessage { smartStopsSetting = SmartStopsSetting.Disable_a188 })
                policy.visible(window) shouldBe false
                policy.visible(window.copy(hasMeaningfulAction = true)) shouldBe true
                policy.submit(settingsMessage { autoPassOption = AutoPassOption.FullControl })
                policy.visible(window) shouldBe true
            }
        }

        test("smart stops leave explicit yields in force and resume after the yield expires") {
            val policy = runtime()
            val window = observation(own = false, phase = PhaseType.COMBAT_DECLARE_BLOCKERS).copy(smartStop = SmartStop.SACRIFICE_BLOCKER)
            assertSoftly {
                policy.requestTurnYield(1)
                policy.visible(window) shouldBe false
                policy.visible(window.copy(turn = 2)) shouldBe true
                val stack = window.copy(turn = 2, stackEmpty = false, stack = listOf(PriorityStackObject(1, 1)))
                policy.visible(stack) shouldBe true
                policy.submit(settingsMessage { stackAutoPassOption = AutoPassOption.ResolveAll })
                policy.visible(stack) shouldBe false
                policy.visible(window.copy(turn = 2)) shouldBe true
            }
        }

        test("manual mana retains its window without creating later empty stops") {
            assertSoftly {
                val policy = runtime()
                policy.visible(observation(phase = PhaseType.UPKEEP).copy(forceVisible = true)).shouldBeTrue()
                policy.visible(observation()).shouldBeFalse()
                policy.visible(observation().copy(promptJustResolved = true)).shouldBeFalse()
                policy.classifyPriorityWindow(observation().copy(forceVisible = true)) shouldBe
                    PriorityWindowDecision.Present(PriorityWindowMode.Visible, autoResolve = false)
            }
        }

        test("transient stops force exact scoped occurrence and expire after leaving it") {
            assertSoftly {
                val policy = runtime()
                policy.submit(
                    settingsMessage {
                        addTransientStops(stop(StopType.UpkeepStep, SettingScope.Team_ac6e, SettingStatus.Set))
                        addTransientStops(stop(StopType.EndStep_ad1f, SettingScope.Opponents, SettingStatus.Set))
                    },
                )
                policy.visible(observation(own = false, phase = PhaseType.UPKEEP)).shouldBeFalse()
                policy.visible(observation(turn = 2, phase = PhaseType.UPKEEP)).shouldBeTrue()
                policy.visible(observation(turn = 2, phase = PhaseType.UPKEEP, stack = listOf(PriorityStackObject(1, 1)))).shouldBeTrue()
                policy.visible(observation(turn = 2, phase = PhaseType.DRAW)).shouldBeFalse()
                policy
                    .takeChangedSettings()!!
                    .transientStopsList
                    .single {
                        it.stopType == StopType.UpkeepStep &&
                            it.appliesTo == SettingScope.Team_ac6e
                    }.status shouldBe
                    SettingStatus.Clear_a3fe
                policy.visible(observation(turn = 3, own = false, phase = PhaseType.END_OF_TURN)).shouldBeTrue()
                policy.visible(observation(turn = 4, phase = PhaseType.UPKEEP)).shouldBeFalse()
                policy.visible(observation(turn = 5, own = false, phase = PhaseType.END_OF_TURN)).shouldBeFalse()
            }
        }

        test("transient stop clear is independent of baseline and other seat") {
            assertSoftly {
                val policy = runtime()
                policy.submit(
                    settingsMessage { addTransientStops(stop(StopType.PrecombatMainPhase, SettingScope.AnyPlayer, SettingStatus.Set)) },
                )
                policy.submit(
                    settingsMessage {
                        addTransientStops(
                            stop(StopType.PrecombatMainPhase, SettingScope.Team_ac6e, SettingStatus.Clear_a3fe),
                        )
                    },
                )
                policy.visible(observation()).shouldBeFalse()
                policy.visible(observation(own = false)).shouldBeTrue()
                policy.isPhaseStopped(1, PhaseType.MAIN1).shouldBeTrue()
                policy
                    .currentSettings()
                    .transientStopsList
                    .single {
                        it.stopType == StopType.PrecombatMainPhase && it.appliesTo == SettingScope.Team_ac6e
                    }.status shouldBe SettingStatus.Clear_a3fe
            }
        }

        test("turn yield expires at turn boundary and publishes restored settings") {
            assertSoftly {
                val policy = runtime()
                policy.visible(observation(turn = 2, meaningful = true)).shouldBeTrue()
                policy.submit(settingsMessage { autoPassOption = AutoPassOption.UnlessOpponentAction }, turnNumber = 2)
                policy.visible(observation(turn = 2, meaningful = true)).shouldBeFalse()
                policy.visible(observation(turn = 3, own = false, phase = PhaseType.END_OF_TURN, meaningful = true)).shouldBeTrue()
                policy.takeChangedSettings()!!.autoPassOption shouldBe AutoPassOption.ResolveMyStackEffects
                policy.takeChangedSettings() shouldBe null
            }
        }

        test("turn yield resumes for opponent additions or an explicit stop and can be cancelled") {
            assertSoftly {
                val policy = runtime()
                policy.visible(observation(meaningful = true))
                policy.submit(settingsMessage { autoPassOption = AutoPassOption.UnlessOpponentAction }, 1)
                policy.visible(observation(meaningful = true, stack = listOf(PriorityStackObject(1, 2)))).shouldBeTrue()
                policy.currentSettings().autoPassOption shouldBe AutoPassOption.ResolveMyStackEffects
                policy.submit(settingsMessage { autoPassOption = AutoPassOption.UnlessOpponentAction }, 1)
                policy.submit(settingsMessage { addTransientStops(stop(StopType.DrawStep, SettingScope.Team_ac6e, SettingStatus.Set)) })
                policy.visible(observation(phase = PhaseType.DRAW)).shouldBeTrue()
                policy.currentSettings().autoPassOption shouldBe AutoPassOption.ResolveMyStackEffects
                policy.submit(settingsMessage { autoPassOption = AutoPassOption.UnlessOpponentAction }, 1)
                policy.submit(settingsMessage { autoPassOption = AutoPassOption.Clear_a465 })
                policy.visible(observation(meaningful = true)).shouldBeTrue()
            }
        }

        test("resolve all follows identities through pops and expires on empty stack") {
            assertSoftly {
                val policy = runtime()
                val bottom = PriorityStackObject(1, 2)
                val top = PriorityStackObject(2, 2)
                policy.visible(observation(meaningful = true, stack = listOf(top, bottom))).shouldBeTrue()
                policy.submit(settingsMessage { stackAutoPassOption = AutoPassOption.ResolveAll })
                policy.visible(observation(meaningful = true, stack = listOf(top, bottom))).shouldBeFalse()
                policy.visible(observation(meaningful = true, stack = listOf(bottom))).shouldBeFalse()
                policy.visible(observation(meaningful = true)).shouldBeTrue()
                policy.takeChangedSettings()!!.stackAutoPassOption shouldBe AutoPassOption.Clear_a465
            }
        }

        test("resolve all interrupts on a new opponent object but accepts own additions") {
            assertSoftly {
                val policy = runtime()
                val original = PriorityStackObject(1, 2)
                policy.visible(observation(meaningful = true, stack = listOf(original)))
                policy.submit(settingsMessage { stackAutoPassOption = AutoPassOption.ResolveAll })
                policy.visible(observation(meaningful = true, stack = listOf(PriorityStackObject(2, 1), original))).shouldBeFalse()
                policy.visible(observation(meaningful = true, stack = listOf(PriorityStackObject(3, 2), original))).shouldBeTrue()
                policy.currentSettings().stackAutoPassOption shouldBe AutoPassOption.Clear_a465
                policy.submit(settingsMessage { stackAutoPassOption = AutoPassOption.ResolveAll })
                policy.submit(settingsMessage { stackAutoPassOption = AutoPassOption.Clear_a465 })
                policy.visible(observation(meaningful = true, stack = listOf(original))).shouldBeTrue()
            }
        }

        test("settings deltas preserve unrelated preferences and clear-all yields does not clear stops") {
            assertSoftly {
                val policy = runtime()
                policy.submit(
                    settingsMessage {
                        addStops(stop(StopType.UpkeepStep, SettingScope.Team_ac6e, SettingStatus.Set))
                        autoPassOption = AutoPassOption.FullControl
                    },
                )
                policy.submit(settingsMessage { clearAllYields = SettingStatus.Set })
                policy.isFullControl().shouldBeFalse()
                policy.isPhaseStopped(1, PhaseType.UPKEEP).shouldBeTrue()
                policy.submit(settingsMessage { clearAllStops = SettingStatus.Set })
                policy.enabledPhaseStops(1) shouldBe emptySet()
                policy.enabledPhaseStops(2) shouldBe emptySet()
            }
        }

        test("replacement game preserves preferences but clears old game controls") {
            assertSoftly {
                val policy = runtime()
                policy.submit(settingsMessage { addStops(stop(StopType.UpkeepStep, SettingScope.Team_ac6e, SettingStatus.Set)) })
                policy.visible(observation())
                policy.submit(
                    settingsMessage {
                        autoPassOption = AutoPassOption.UnlessOpponentAction
                        addTransientStops(stop(StopType.DrawStep, SettingScope.Team_ac6e, SettingStatus.Set))
                    },
                    1,
                )
                policy.installPhaseStops(10, 20)
                policy.isPhaseStopped(10, PhaseType.UPKEEP).shouldBeTrue()
                policy.currentSettings().autoPassOption shouldBe AutoPassOption.ResolveMyStackEffects
                policy
                    .currentSettings()
                    .transientStopsList
                    .all { it.status == SettingStatus.Clear_a3fe }
                    .shouldBeTrue()
            }
        }
        test("explicit yield commands replace full control and each other atomically") {
            assertSoftly {
                val policy = runtime()
                val stack = listOf(PriorityStackObject(1, 2))
                policy.visible(observation(meaningful = true, stack = stack))
                policy.submit(settingsMessage { autoPassOption = AutoPassOption.FullControl })
                policy.submit(
                    settingsMessage {
                        autoPassOption = AutoPassOption.Clear_a465
                        stackAutoPassOption = AutoPassOption.ResolveAll
                    },
                )
                policy.currentSettings().autoPassOption shouldBe AutoPassOption.ResolveMyStackEffects
                policy.visible(observation(meaningful = true, stack = stack)).shouldBeFalse()
                policy.submit(
                    settingsMessage {
                        autoPassOption = AutoPassOption.UnlessOpponentAction
                        stackAutoPassOption = AutoPassOption.Clear_a465
                    },
                    1,
                )
                policy.currentSettings().stackAutoPassOption shouldBe AutoPassOption.Clear_a465
                policy.visible(observation(meaningful = true)).shouldBeFalse()
            }
        }

        test("a controlled player's own turn uses the controlling player's phase stops") {
            assertSoftly {
                val policy = runtime()
                policy.classifyPriorityWindow(observation(meaningful = true).copy(playerId = 2, stopOwnerId = 1)) shouldBe
                    PriorityWindowDecision.Present(PriorityWindowMode.Visible, autoResolve = false)
                policy.classifyPriorityWindow(observation(meaningful = true).copy(playerId = 2, stopOwnerId = 2)) shouldBe
                    PriorityWindowDecision.Skip(AutoPassReason.SmartPhaseSkip)
            }
        }
    })

private fun observation(
    own: Boolean = true,
    phase: PhaseType = PhaseType.MAIN1,
    meaningful: Boolean = false,
    turn: Int = 1,
    stack: List<PriorityStackObject> = emptyList(),
) = PriorityWindowObservation(
    isOwnTurn = own,
    phase = phase,
    smartPhaseSkip = true,
    promptJustResolved = false,
    stackEmpty = stack.isEmpty(),
    forceVisible = false,
    hasMeaningfulAction = meaningful,
    turn = turn,
    playerId = 1,
    stack = stack,
)

private val stopPhases =
    listOf(
        PhaseType.UPKEEP,
        PhaseType.DRAW,
        PhaseType.MAIN1,
        PhaseType.COMBAT_BEGIN,
        PhaseType.COMBAT_DECLARE_ATTACKERS,
        PhaseType.COMBAT_DECLARE_BLOCKERS,
        PhaseType.COMBAT_FIRST_STRIKE_DAMAGE,
        PhaseType.COMBAT_DAMAGE,
        PhaseType.COMBAT_END,
        PhaseType.MAIN2,
        PhaseType.END_OF_TURN,
    )

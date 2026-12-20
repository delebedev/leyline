package leyline.game.state

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.UnitTag
import leyline.bridge.types.ForgeCardId
import leyline.game.state.EffectTracker

class EffectTrackerTest :
    FunSpec({

        tags(UnitTag)

        test("grant slot changes retire the old object ability identity") {
            val tracker = EffectTracker()
            val first = EffectTracker.GrantedAbilityEntry(1L, 10L, 1000, 50)
            val second = EffectTracker.GrantedAbilityEntry(2L, 20L, 1000, 51)
            tracker.diffGrantedAbilities(mapOf(100 to listOf(first, second)))
            val change = tracker.diffGrantedAbilities(mapOf(100 to listOf(second.copy(uniqueAbilityId = 50))))
            assertSoftly {
                change.destroyed.map { it.uniqueAbilityId }.sorted() shouldBe listOf(50, 51)
                change.created.single().uniqueAbilityId shouldBe 50
                tracker.activeGrantedAbilities().single().uniqueAbilityId shouldBe 50
            }
        }

        test("removal payload changes retire the old effect and keep unchanged removals stable") {
            val tracker = EffectTracker()
            val narrow = EffectTracker.RemovalEntry(1L, 10L, listOf(101))
            val other = EffectTracker.RemovalEntry(2L, 20L, null)
            val first = tracker.diffAbilityRemovals(mapOf(100 to listOf(narrow), 200 to listOf(other)))
            val oldId = first.created.single { it.cardInstanceId == 100 }.syntheticId
            val change =
                tracker.diffAbilityRemovals(
                    mapOf(100 to listOf(narrow.copy(removedAbilityGrpIds = listOf(101, 102))), 200 to listOf(other)),
                )
            assertSoftly {
                change.destroyed.map { it.syntheticId } shouldBe listOf(oldId)
                change.created.single().removedAbilityGrpIds shouldBe listOf(101, 102)
                change.created.single().syntheticId shouldNotBe oldId
                tracker
                    .diffAbilityRemovals(
                        mapOf(100 to listOf(narrow.copy(removedAbilityGrpIds = listOf(101, 102))), 200 to listOf(other)),
                    ).let {
                        it.created.shouldBeEmpty()
                        it.destroyed.shouldBeEmpty()
                    }
            }
        }

        // protocol: LayeredEffectCreated.dormant-static
        test("a static that does not apply at entry keeps its identity until it applies, and a later lapse introduces none") {
            val tracker = EffectTracker()
            val case = ForgeCardId(9)
            val unsolved = listOf(EffectTracker.PtStatic(case, 5L, applies = false))
            val solved = listOf(EffectTracker.PtStatic(case, 5L, applies = true))
            val boost = EffectTracker.BoostEntry(1L, 5L, 1, 0, sourceForgeCardId = case)
            val entry = tracker.diffBoosts(emptyMap(), unsolved)
            val identity = entry.introduced.single().syntheticId
            tracker.diffBoosts(emptyMap(), unsolved).introduced.shouldBeEmpty()
            val solve = tracker.diffBoosts(mapOf(101 to listOf(boost), 102 to listOf(boost)), solved)
            val lapse = tracker.diffBoosts(emptyMap(), unsolved)
            assertSoftly {
                solve.introduced.shouldBeEmpty()
                solve.created.single().syntheticId shouldBe identity
                solve.created.single().introducedEarlier shouldBe true
                solve.created.single().affectedCardInstanceIds shouldBe listOf(101, 102)
                lapse.destroyed.single().syntheticId shouldBe identity
                lapse.introduced.shouldBeEmpty()
                tracker.diffBoosts(emptyMap(), emptyList()).destroyed.shouldBeEmpty()
            }
        }

        test("a dormant identity ends when its static leaves the battlefield unapplied") {
            val tracker = EffectTracker()
            val unsolved = listOf(EffectTracker.PtStatic(ForgeCardId(9), 5L, applies = false))
            val identity =
                tracker
                    .diffBoosts(emptyMap(), unsolved)
                    .introduced
                    .single()
                    .syntheticId
            val left = tracker.diffBoosts(emptyMap(), emptyList())
            assertSoftly {
                left.destroyed.single().syntheticId shouldBe identity
                left.introduced.shouldBeEmpty()
                tracker
                    .diffBoosts(emptyMap(), unsolved)
                    .introduced
                    .single()
                    .syntheticId shouldNotBe identity
            }
        }

        test("allocates synthetic IDs starting at 7002") {
            val tracker = EffectTracker()
            assertSoftly {
                tracker.nextEffectId() shouldBe 7002
                tracker.nextEffectId() shouldBe 7003
                tracker.nextEffectId() shouldBe 7004
            }
        }

        test("reset clears ID counter back to 7002") {
            val tracker = EffectTracker()
            tracker.nextEffectId() // 7002
            tracker.nextEffectId() // 7003
            tracker.resetAll()
            tracker.nextEffectId() shouldBe 7002
        }

        test("frozen state seeds an equivalent private planner") {
            val tracker = EffectTracker()
            val state = tracker.freeze()
            tracker.emitInitEffectsOnce()
            tracker.diffBoosts(
                mapOf(100 to listOf(EffectTracker.BoostEntry(timestamp = 1L, staticId = 2L, power = 1, toughness = 1))),
            )

            tracker.load(state)

            tracker.freeze() shouldBe state
        }

        test("diffBoosts detects new effect and returns it as created") {
            val tracker = EffectTracker()
            val boosts =
                mapOf(
                    100 to listOf(EffectTracker.BoostEntry(timestamp = 1L, staticId = 0L, power = 3, toughness = 3)),
                )
            val result = tracker.diffBoosts(boosts)
            assertSoftly {
                result.created.size shouldBe 1
                result.created[0].cardInstanceId shouldBe 100
                result.created[0].powerDelta shouldBe 3
                result.created[0].toughnessDelta shouldBe 3
                result.destroyed.shouldBeEmpty()
            }
        }

        test("diffBoosts detects removed effect and returns it as destroyed") {
            val tracker = EffectTracker()
            val boosts1 =
                mapOf(
                    100 to listOf(EffectTracker.BoostEntry(timestamp = 1L, staticId = 0L, power = 3, toughness = 3)),
                )
            tracker.diffBoosts(boosts1)
            val result = tracker.diffBoosts(emptyMap())
            assertSoftly {
                result.created.shouldBeEmpty()
                result.destroyed.size shouldBe 1
                result.destroyed[0].cardInstanceId shouldBe 100
            }
        }

        test("diffBoosts stable effect across two diffs produces no events") {
            val tracker = EffectTracker()
            val boosts =
                mapOf(
                    100 to listOf(EffectTracker.BoostEntry(timestamp = 1L, staticId = 0L, power = 1, toughness = 1)),
                )
            tracker.diffBoosts(boosts)
            val result = tracker.diffBoosts(boosts)
            result.created.shouldBeEmpty()
            result.destroyed.shouldBeEmpty()
        }

        test("boost attribution persists from creation without changing fingerprint identity") {
            val tracker = EffectTracker()
            val original = EffectTracker.BoostEntry(1L, 5L, 2, 3, sourceAbilityGrpId = 42)
            val refreshed = original.copy(sourceAbilityGrpId = 99)

            val created = tracker.diffBoosts(mapOf(100 to listOf(original))).created.single()
            val unchanged = tracker.diffBoosts(mapOf(100 to listOf(refreshed)))
            val destroyed = tracker.diffBoosts(emptyMap()).destroyed.single()

            assertSoftly {
                created.sourceAbilityGrpId shouldBe 42
                unchanged.created.shouldBeEmpty()
                unchanged.destroyed.shouldBeEmpty()
                destroyed shouldBe created
            }
        }

        test("boosts from one static source share one effect row") {
            val source = ForgeCardId(900)
            val boosts =
                mapOf(
                    101 to listOf(EffectTracker.BoostEntry(1L, 7L, 1, 0, sourceForgeCardId = source)),
                    102 to listOf(EffectTracker.BoostEntry(1L, 7L, 1, 0, sourceForgeCardId = source)),
                    103 to listOf(EffectTracker.BoostEntry(1L, 7L, 1, 0, sourceForgeCardId = source)),
                )

            val created = EffectTracker().diffBoosts(boosts).created.single()

            assertSoftly {
                created.cardInstanceId shouldBe 101
                created.affectedCardInstanceIds shouldBe listOf(101, 102, 103)
                created.sourceForgeCardId shouldBe source
            }
        }

        test("diffBoosts handles multiple effects on same card") {
            val tracker = EffectTracker()
            val boosts =
                mapOf(
                    100 to
                        listOf(
                            EffectTracker.BoostEntry(timestamp = 1L, staticId = 0L, power = 3, toughness = 3),
                            EffectTracker.BoostEntry(timestamp = 2L, staticId = 5L, power = 1, toughness = 1),
                        ),
                )
            val result = tracker.diffBoosts(boosts)
            result.created.size shouldBe 2
            result.created[0].syntheticId shouldNotBe result.created[1].syntheticId
        }

        test("emitInitEffectsOnce returns 3 Created+Destroyed pairs with IDs 7002-7004") {
            val tracker = EffectTracker()
            val result = tracker.emitInitEffectsOnce()

            assertSoftly {
                result.created.size shouldBe 3
                result.destroyed.size shouldBe 3
                result.created.map { it.syntheticId } shouldBe listOf(7002, 7003, 7004)
                result.destroyed.map { it.syntheticId } shouldBe listOf(7002, 7003, 7004)
            }

            // Next ID after init should be 7005
            tracker.nextEffectId() shouldBe 7005
        }

        test("emitInitEffectsOnce only fires once") {
            val tracker = EffectTracker()
            val first = tracker.emitInitEffectsOnce()
            first.created.size shouldBe 3

            val second = tracker.emitInitEffectsOnce()
            second.created.shouldBeEmpty()
            second.destroyed.shouldBeEmpty()
        }

        test("resetAll allows init effects to fire again") {
            val tracker = EffectTracker()
            tracker.emitInitEffectsOnce()
            tracker.resetAll()
            val result = tracker.emitInitEffectsOnce()
            result.created.size shouldBe 3
            result.created.map { it.syntheticId } shouldBe listOf(7002, 7003, 7004)
        }

        test("resetAll clears active effects") {
            val tracker = EffectTracker()
            val boosts =
                mapOf(
                    100 to listOf(EffectTracker.BoostEntry(timestamp = 1L, staticId = 0L, power = 1, toughness = 1)),
                )
            tracker.diffBoosts(boosts)
            tracker.resetAll()
            val result = tracker.diffBoosts(boosts)
            result.created.size shouldBe 1
        }

        // --- Keyword tracking ---

        test("diffKeywords creates entry on first call") {
            val tracker = EffectTracker()
            val input = mapOf(100 to listOf(EffectTracker.KeywordEntry(1L, 0L, "Trample")))
            val diff = tracker.diffKeywords(input)
            assertSoftly {
                diff.created.size shouldBe 1
                diff.created[0].keyword shouldBe "Trample"
                diff.created[0].cardInstanceId shouldBe 100
                diff.destroyed.shouldBeEmpty()
            }
        }

        test("diffKeywords returns empty when keyword persists") {
            val tracker = EffectTracker()
            val input = mapOf(100 to listOf(EffectTracker.KeywordEntry(1L, 0L, "Trample")))
            tracker.diffKeywords(input)
            val diff2 = tracker.diffKeywords(input)
            diff2.created.shouldBeEmpty()
            diff2.destroyed.shouldBeEmpty()
        }

        test("keyword attribution persists from creation without changing fingerprint identity") {
            val tracker = EffectTracker()
            val original =
                EffectTracker.KeywordEntry(
                    1L,
                    5L,
                    "Trample",
                    affectorForgeCardId = ForgeCardId(42),
                )
            val refreshed = original.copy(affectorForgeCardId = ForgeCardId(99))

            val created = tracker.diffKeywords(mapOf(100 to listOf(original))).created.single()
            val unchanged = tracker.diffKeywords(mapOf(100 to listOf(refreshed)))
            val destroyed = tracker.diffKeywords(emptyMap()).destroyed.single()

            assertSoftly {
                created.affectorForgeCardId shouldBe ForgeCardId(42)
                unchanged.created.shouldBeEmpty()
                unchanged.destroyed.shouldBeEmpty()
                destroyed shouldBe created
            }
        }

        test("diffKeywords destroys entry when keyword removed") {
            val tracker = EffectTracker()
            val input = mapOf(100 to listOf(EffectTracker.KeywordEntry(1L, 0L, "Trample")))
            tracker.diffKeywords(input)
            val diff2 = tracker.diffKeywords(emptyMap())
            diff2.destroyed.size shouldBe 1
            diff2.created.shouldBeEmpty()
        }

        test("diffKeywords keeps distinct keywords from one static ability") {
            val tracker = EffectTracker()
            val input =
                mapOf(
                    100 to
                        listOf(
                            EffectTracker.KeywordEntry(1L, 7L, "Flying"),
                            EffectTracker.KeywordEntry(1L, 7L, "Vigilance"),
                        ),
                )

            val diff = tracker.diffKeywords(input)

            diff.created.map { it.keyword }.toSet() shouldBe setOf("Flying", "Vigilance")
        }

        test("keyword and boost effects share the same ID counter") {
            val tracker = EffectTracker()
            tracker.nextEffectId() // simulate a boost taking the first ID
            val input = mapOf(100 to listOf(EffectTracker.KeywordEntry(1L, 0L, "Trample")))
            val diff = tracker.diffKeywords(input)
            diff.created[0].syntheticId shouldBeGreaterThan EffectTracker.INITIAL_EFFECT_ID
        }
    })

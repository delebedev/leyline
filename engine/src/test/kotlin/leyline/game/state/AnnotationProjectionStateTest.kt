package leyline.game.state

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.event.GameEvent

class AnnotationProjectionStateTest :
    FunSpec({
        tags(UnitTag)

        test("resolution start survives a committed frame and completion permits a later lifecycle") {
            val first = AnnotationProjectionState.Planner(AnnotationProjectionState())
            first.startResolution(100) shouldBe true
            val next = AnnotationProjectionState.Planner(first.freeze())
            next.startResolution(100) shouldBe false
            next.startResolution(101) shouldBe true
            next.completeResolution(100)
            next.startResolution(100) shouldBe true
        }

        test("discarded journal reduction leaves every lifecycle family unchanged") {
            val before = AnnotationProjectionState()

            val discarded = AnnotationProjectionState.Planner(before)
            discarded.recordAbility(AbilityWireIdentity(132, 118, 28, 147760))
            discarded.recordSpellCast(GameEvent.SpellCast(ForgeCardId(1), SeatId(1), spellGrpId = 95537), 95537)
            discarded.recordSpellResolution(GameEvent.SpellResolved(ForgeCardId(1), hasFizzled = false, spellGrpId = 95537), 95537)
            discarded.recordParadigmSourceStackIid(ForgeCardId(2), 134)
            discarded.recordDecayedCleanupSource(ForgeCardId(3))
            val controlLayer = LegacyControlLayer(7005, SeatId(1))
            discarded.replaceLegacyControlLayers(mapOf(ForgeCardId(4) to controlLayer))

            assertSoftly {
                before shouldBe AnnotationProjectionState()
                discarded
                    .freeze()
                    .abilityLineage
                    .find(132)
                    ?.sourceIidAtCreate shouldBe 118
                discarded
                    .freeze()
                    .pendingSpellCasts
                    .find(ForgeCardId(1), 95537)
                    ?.spellGrpId shouldBe 95537
                discarded
                    .freeze()
                    .pendingSpellResolutions
                    .find(ForgeCardId(1), 95537)
                    ?.spellGrpId shouldBe 95537
                discarded.freeze().paradigmSourceStackIids[ForgeCardId(2)] shouldBe 134
                discarded.freeze().decayedCleanupSources shouldBe setOf(ForgeCardId(3))
                discarded.freeze().legacyControlLayers shouldBe mapOf(ForgeCardId(4) to controlLayer)
            }
        }

        test("equal reductions produce an equal next journal with same-frame lookup and consume") {
            fun reduce(): AnnotationProjectionState {
                val planner = AnnotationProjectionState.Planner(AnnotationProjectionState())
                val cast = GameEvent.SpellCast(ForgeCardId(1), SeatId(1), spellGrpId = 95537)
                planner.recordSpellCast(cast, 95537)
                planner.pendingSpellCast(ForgeCardId(1), 95537) shouldBe cast
                planner.consumeSpellCast(ForgeCardId(1))
                planner.recordAbility(AbilityWireIdentity(132, 118, 28, 147760))
                planner.consumeAbility(132)?.abilityGrpId shouldBe 147760
                return planner.freeze()
            }

            val first = reduce()
            val second = reduce()

            assertSoftly {
                first shouldBe second
                first.pendingSpellCasts
                    .find(ForgeCardId(1), 95537)
                    .shouldBeNull()
            }
        }

        test("consuming an older spell retains a newer shared face fallback") {
            val older = "older"
            val newer = "newer"
            val faceGrpId = 95537
            val journal =
                PendingSpellEventRegistry<String>()
                    .record(ForgeCardId(1), faceGrpId, older)
                    .record(ForgeCardId(2), faceGrpId, newer)

            journal.consume(ForgeCardId(1)).find(ForgeCardId(3), faceGrpId) shouldBe newer
        }

        test("replacing an older spell retains a newer shared face fallback") {
            val firstFaceGrpId = 95537
            val secondFaceGrpId = 95538
            val journal =
                PendingSpellEventRegistry<String>()
                    .record(ForgeCardId(1), firstFaceGrpId, "older")
                    .record(ForgeCardId(2), firstFaceGrpId, "newer")
                    .record(ForgeCardId(1), secondFaceGrpId, "older-replaced")

            journal.find(ForgeCardId(3), firstFaceGrpId) shouldBe "newer"
        }

        test("all annotation journal lifecycles reduce from one tentative value") {
            val planner = AnnotationProjectionState.Planner(AnnotationProjectionState())
            val cardId = ForgeCardId(1)
            val cast = GameEvent.SpellCast(cardId, SeatId(1), spellGrpId = 95537)
            val resolution = GameEvent.SpellResolved(cardId, hasFizzled = false, spellGrpId = 95537)

            planner.recordAbility(AbilityWireIdentity(132, 118, 28, 147760))
            planner.consumeAbility(132)?.abilityGrpId shouldBe 147760
            planner.recordSpellCast(cast, 95537)
            planner.recordSpellResolution(resolution, 95537)
            planner.consumeSpellCast(cardId)
            planner.consumeSpellResolution(cardId)
            planner.recordParadigmSourceStackIid(cardId, 134)
            planner.recordParadigmSourceStackIidIfAbsent(cardId, 135)
            planner.recordDecayedCleanupSource(cardId)
            planner.clearDecayedCleanupSource(cardId)
            planner.replaceLegacyControlLayers(mapOf(cardId to LegacyControlLayer(7005, SeatId(1))))
            planner.replaceLegacyControlLayers(emptyMap())

            val next = planner.freeze()
            assertSoftly {
                next.abilityLineage.find(132).shouldBeNull()
                next.pendingSpellCasts.find(cardId, 95537).shouldBeNull()
                next.pendingSpellResolutions.find(cardId, 95537).shouldBeNull()
                next.paradigmSourceStackIids[cardId] shouldBe 134
                next.decayedCleanupSources shouldBe emptySet()
                next.legacyControlLayers shouldBe emptyMap()
            }
        }
    })

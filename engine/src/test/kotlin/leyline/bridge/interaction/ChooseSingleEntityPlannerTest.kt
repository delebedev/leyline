package leyline.bridge.interaction

import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.spellability.AbilitySub
import forge.game.spellability.AlternativeCost
import forge.game.spellability.SpellAbility
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.ResolutionAbilityShape
import leyline.bridge.types.PromptCandidateKind
import leyline.bridge.types.PromptCandidateRefDto

class ChooseSingleEntityPlannerTest :
    FunSpec({
        tags(UnitTag)
        beforeSpec { GameBootstrap.initializeCardDatabase(quiet = true) }

        test("private search reveal contract excludes top-card dig effects") {
            assertSoftly {
                ChooseSingleEntityPlanner.isLibrarySearchAbility(changeZoneSa()) shouldBe true
                ChooseSingleEntityPlanner.isLibrarySearchAbility(digSa()) shouldBe false
                ChooseSingleEntityPlanner.isLibrarySearchAbility(genericSa()) shouldBe false
            }
        }

        test("delayed look does not make Dig a full-library search") {
            val refs = listOf(0, 1).map { PromptCandidateRefDto(it, PromptCandidateKind.Card, it + 1, "Library") }
            val plan =
                ChooseSingleEntityPlanner.plan(
                    ChooseSingleEntityContext(digSa(), false, true, refs.size, refs, false, false),
                )
            assertSoftly {
                plan.semantic shouldBe PromptSemantic.SelectNResolution
                plan.isSearch shouldBe false
                plan.resolutionRouteInput?.isHiddenLibraryCardChoice shouldBe true
            }
        }

        test("delayed reveal does not turn a graveyard choice into library search") {
            val graveyardRefs = refs.map { it.copy(zone = "Graveyard") }
            val plan =
                planFor(
                    abilitySub(ApiType.ChangeZone, mapOf("Origin" to "Graveyard")),
                    candidateRefs = graveyardRefs,
                    hasDelayedReveal = true,
                )
            assertSoftly {
                plan.semantic shouldBe PromptSemantic.SelectNResolution
                plan.isSearch shouldBe false
                planFor(changeZoneSa(), candidateRefs = libraryRefs, hasDelayedReveal = true).semantic shouldBe PromptSemantic.Search
                val mixedRefs = listOf(libraryRefs[0], graveyardRefs[1])
                val mixedSearch = abilitySub(ApiType.ChangeZone, mapOf("Origin" to "Library,Graveyard"))
                planFor(mixedSearch, candidateRefs = mixedRefs, hasDelayedReveal = true).semantic shouldBe PromptSemantic.Search
                planFor(mixedSearch, candidateRefs = graveyardRefs, hasDelayedReveal = true).semantic shouldBe PromptSemantic.Search
                planFor(mixedSearch, candidateRefs = refs, hasDelayedReveal = true).semantic shouldBe PromptSemantic.SelectNResolution
            }
        }

        test("mutate uses special route") {
            val plan = planFor(mutateSa())

            plan.routePolicy shouldBe ChooseSingleEntityRoutePolicy.MutateTopCard
        }

        test("active reveal over card options uses special route") {
            val plan = planFor(genericSa(), activeReveal = true)

            plan.routePolicy shouldBe ChooseSingleEntityRoutePolicy.ActiveReveal
        }

        test("special routes keep precedence over mandatory single-option auto-return") {
            assertSoftly {
                planFor(mutateSa(), activeReveal = true, optionCount = 1).routePolicy shouldBe
                    ChooseSingleEntityRoutePolicy.MutateTopCard
                planFor(genericSa(), activeReveal = true, optionCount = 1).routePolicy shouldBe
                    ChooseSingleEntityRoutePolicy.ActiveReveal
            }
        }

        test("mandatory single option auto-returns without prompt refs") {
            val plan = planFor(genericSa(), optionCount = 1, isOptional = false)

            assertSoftly(plan) {
                routePolicy shouldBe ChooseSingleEntityRoutePolicy.AutoReturnFirst
                candidateRefsPolicy shouldBe CandidateRefsPolicy.None
                candidateRefsPolicy.candidateRefs(refs).shouldBeEmpty()
            }
        }

        test("regular prompted semantics follow spell ability shape") {
            assertSoftly {
                planFor(legendRuleSa()).semantic shouldBe PromptSemantic.SelectNLegendRule
                planFor(changeZoneSa(), candidateRefs = libraryRefs).semantic shouldBe PromptSemantic.Search
                val defined = changeZoneSa(mapOf("ChooseFromDefined" to "Remembered.Blue"))
                planFor(defined, candidateRefs = libraryRefs).semantic shouldBe PromptSemantic.Search
                val revealed = planFor(defined, candidateRefs = libraryRefs, definedLibraryReveal = true)
                revealed.semantic shouldBe PromptSemantic.SelectNResolution
                revealed.resolutionRouteInput?.abilityShape shouldBe ResolutionAbilityShape.LibraryChoice
                planFor(changeZoneSa(), optionCount = libraryRefs.size + 1, candidateRefs = libraryRefs).semantic shouldBe
                    PromptSemantic.SelectNResolution
                planFor(changeZoneSa()).semantic shouldBe PromptSemantic.SelectNResolution
                planFor(genericSa(), hasDelayedReveal = true).semantic shouldBe PromptSemantic.SelectNResolution
                planFor(learnSa()).semantic shouldBe PromptSemantic.LearnLesson
                planFor(manifestDreadSa()).semantic shouldBe PromptSemantic.ManifestDread
                planFor(genericSa()).semantic shouldBe PromptSemantic.SelectNResolution
            }
        }

        test("only Dig over exact library Card candidates selects projected Resolution") {
            assertSoftly {
                planFor(digSa(), candidateRefs = libraryRefs).resolutionRouteInput?.isHiddenLibraryCardChoice shouldBe true
                planFor(digSa(), optionCount = libraryRefs.size + 1, candidateRefs = libraryRefs)
                    .resolutionRouteInput
                    ?.isHiddenLibraryCardChoice shouldBe false
                planFor(digSa()).resolutionRouteInput?.isHiddenLibraryCardChoice shouldBe false
                planFor(genericSa(), candidateRefs = libraryRefs).resolutionRouteInput?.isHiddenLibraryCardChoice shouldBe false
            }
        }

        test("Play over library cards its ability identified selects the library choice") {
            val plan = planFor(playSa(mapOf("Valid" to "Card.IsRemembered+nonLand")), isOptional = true, candidateRefs = libraryRefs)

            assertSoftly(plan) {
                routePolicy shouldBe ChooseSingleEntityRoutePolicy.Prompt
                semantic shouldBe PromptSemantic.SelectNResolution
                min shouldBe 0
                resolutionRouteInput?.abilityShape shouldBe ResolutionAbilityShape.LibraryChoice
                resolutionRouteInput?.isHiddenLibraryCardChoice shouldBe true
                candidateRefsPolicy shouldBe CandidateRefsPolicy.Selectable
                sourceIdPolicy shouldBe SourceIdPolicy.HostCard
            }
        }

        test("ChangeZone without looking chooses among its library cards instead of searching") {
            val plan = planFor(changeZoneSa(mapOf("NoLooking" to "True", "ChangeType" to "Card.IsRemembered")), candidateRefs = libraryRefs)

            assertSoftly(plan) {
                routePolicy shouldBe ChooseSingleEntityRoutePolicy.Prompt
                semantic shouldBe PromptSemantic.SelectNResolution
                isSearch shouldBe false
                resolutionRouteInput?.abilityShape shouldBe ResolutionAbilityShape.LibraryChoice
                candidateRefsPolicy shouldBe CandidateRefsPolicy.Selectable
                sourceIdPolicy shouldBe SourceIdPolicy.HostCard
            }
        }

        test("Play identifies its library cards only through identified Defined cards or fully narrowed Valid filters") {
            fun shape(params: Map<String, String>) =
                planFor(playSa(params), isOptional = true, candidateRefs = libraryRefs).resolutionRouteInput?.abilityShape

            assertSoftly {
                shape(mapOf("Defined" to "Imprinted")) shouldBe ResolutionAbilityShape.LibraryChoice
                shape(mapOf("Defined" to "Remembered.nonLand")) shouldBe ResolutionAbilityShape.LibraryChoice
                shape(mapOf("Defined" to "TopOfLibrary")) shouldBe ResolutionAbilityShape.Other
                shape(mapOf("Defined" to "ValidLibrary Card.YouOwn")) shouldBe ResolutionAbilityShape.Other
                shape(mapOf("Valid" to "Card.IsImprinted")) shouldBe ResolutionAbilityShape.LibraryChoice
                shape(mapOf("Valid" to "Instant.IsRemembered,Sorcery.IsRemembered")) shouldBe ResolutionAbilityShape.LibraryChoice
                shape(mapOf("Valid" to "Card.IsRemembered+Instant,Card.Sorcery")) shouldBe ResolutionAbilityShape.Other
                shape(mapOf("Valid" to "Instant,Sorcery")) shouldBe ResolutionAbilityShape.Other
                planFor(playSa(mapOf("Valid" to "Instant,Sorcery")), isOptional = true, candidateRefs = libraryRefs)
                    .resolutionRouteInput
                    ?.isHiddenLibraryCardChoice shouldBe false
            }
        }

        test("source-aware paths include the host card id") {
            assertSoftly {
                planFor(learnSa()).sourceIdPolicy shouldBe SourceIdPolicy.HostCard
                planFor(manifestDreadSa()).sourceIdPolicy shouldBe SourceIdPolicy.HostCard
                planFor(digSa(), candidateRefs = libraryRefs).sourceIdPolicy shouldBe SourceIdPolicy.HostCard
                planFor(legendRuleSa()).sourceIdPolicy shouldBe SourceIdPolicy.None
                planFor(changeZoneSa()).sourceIdPolicy shouldBe SourceIdPolicy.None
                planFor(genericSa()).sourceIdPolicy shouldBe SourceIdPolicy.None
            }
        }

        test("Manifest Dread leaves private candidate projection to its bound route") {
            val plan = planFor(manifestDreadSa())

            assertSoftly(plan) {
                candidateRefsPolicy shouldBe CandidateRefsPolicy.Selectable
                candidateRefsPolicy.candidateRefs(refs) shouldBe refs
                candidateRefsPolicy.unfilteredRefs(refs, semantic).shouldBeEmpty()
            }
        }

        test("complete player choices use selectable compatibility refs") {
            val players = listOf(0, 1).map { PromptCandidateRefDto(it, PromptCandidateKind.Player, it + 1) }
            val plan = planFor(genericSa(), candidateRefs = players)
            assertSoftly(plan) {
                routePolicy shouldBe ChooseSingleEntityRoutePolicy.Prompt
                semantic shouldBe PromptSemantic.Generic
                candidateRefsPolicy shouldBe CandidateRefsPolicy.Selectable
                candidateRefsPolicy.candidateRefs(players) shouldBe players
                resolutionRouteInput shouldBe null
                planFor(genericSa(), optionCount = 3, candidateRefs = players).semantic shouldBe PromptSemantic.SelectNResolution
            }
        }

        test("regular prompted paths include candidate refs") {
            val plan = planFor(genericSa())

            assertSoftly(plan) {
                routePolicy shouldBe ChooseSingleEntityRoutePolicy.Prompt
                candidateRefsPolicy shouldBe CandidateRefsPolicy.SelectableAndUnfilteredForResolution
                candidateRefsPolicy.candidateRefs(refs) shouldBe refs
                candidateRefsPolicy.unfilteredRefs(refs, semantic) shouldBe refs
            }
        }
    })

private val refs =
    listOf(
        PromptCandidateRefDto(index = 0, kind = PromptCandidateKind.Card, entityId = 10, zone = "Hand"),
        PromptCandidateRefDto(index = 1, kind = PromptCandidateKind.Card, entityId = 11, zone = "Hand"),
    )
private val libraryRefs = refs.map { it.copy(zone = "Library") }

private fun planFor(
    sa: SpellAbility,
    isOptional: Boolean = false,
    hasDelayedReveal: Boolean = false,
    optionCount: Int = refs.size,
    candidateRefs: List<PromptCandidateRefDto> = refs,
    activeReveal: Boolean = false,
    definedLibraryReveal: Boolean = false,
): ChooseSingleEntityPlan =
    ChooseSingleEntityPlanner.plan(
        ChooseSingleEntityContext(
            sa = sa,
            isOptional = isOptional,
            hasDelayedReveal = hasDelayedReveal,
            optionCount = optionCount,
            candidateRefs = candidateRefs.take(optionCount),
            activeReveal = activeReveal,
            allCandidatesProjectable = candidateRefs.take(optionCount).all { it.zone != "Library" },
            definedLibraryReveal = definedLibraryReveal,
        ),
    )

private fun mutateSa(): SpellAbility = genericSa().also { it.setAlternativeCost(AlternativeCost.Mutate) }

private fun legendRuleSa(): SpellAbility = abilitySub(ApiType.InternalLegendaryRule)

private fun changeZoneSa(params: Map<String, String> = emptyMap()): SpellAbility =
    abilitySub(ApiType.ChangeZone, mapOf("Origin" to "Library") + params)

private fun learnSa(): SpellAbility = abilitySub(ApiType.Learn)

private fun manifestDreadSa(): SpellAbility = abilitySub(ApiType.ManifestDread)

private fun genericSa(): SpellAbility = abilitySub(ApiType.ChooseCard)

private fun digSa(): SpellAbility = abilitySub(ApiType.Dig)

private fun playSa(params: Map<String, String>): SpellAbility = abilitySub(ApiType.Play, params)

private fun abilitySub(
    api: ApiType,
    params: Map<String, String> = emptyMap(),
): AbilitySub = AbilitySub(api, Card(7, null).also { it.name = "Host" }, null, params)

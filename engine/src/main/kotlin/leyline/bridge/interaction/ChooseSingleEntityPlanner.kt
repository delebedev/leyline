package leyline.bridge.interaction

import forge.game.ability.ApiType
import forge.game.spellability.SpellAbility
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.ResolutionAbilityShape
import leyline.bridge.handoff.ResolutionRouteInput
import leyline.bridge.types.PromptCandidateKind
import leyline.bridge.types.PromptCandidateRefDto

enum class ChooseSingleEntityRoutePolicy {
    MutateTopCard,
    ActiveReveal,
    AutoReturnFirst,
    Prompt,
}

data class ChooseSingleEntityContext(
    val sa: SpellAbility?,
    val isOptional: Boolean,
    val hasDelayedReveal: Boolean,
    val optionCount: Int,
    val candidateRefs: List<PromptCandidateRefDto>,
    val activeReveal: Boolean,
    val allCandidatesProjectable: Boolean,
    val definedLibraryReveal: Boolean = false,
)

data class ChooseSingleEntityPlan(
    val routePolicy: ChooseSingleEntityRoutePolicy,
    val semantic: PromptSemantic,
    val min: Int,
    val max: Int,
    val candidateRefsPolicy: CandidateRefsPolicy,
    val sourceIdPolicy: SourceIdPolicy,
    val isSearch: Boolean,
    val isLearn: Boolean,
    val isLegendRule: Boolean,
    val resolutionRouteInput: ResolutionRouteInput?,
)

object ChooseSingleEntityPlanner {
    fun isLibrarySearchAbility(sa: SpellAbility?): Boolean =
        SpellAbilityShapes.isLibrarySearch(sa) || sa?.hasParam("QuasiLibrarySearch") == true

    private fun isDelayedLibrarySearch(
        context: ChooseSingleEntityContext,
        input: ResolutionRouteInput,
    ): Boolean =
        context.hasDelayedReveal &&
            input.isCompleteCardChoice &&
            input.candidateZones.all { it == "Library" || it == "Graveyard" } &&
            context.sa
                ?.getParam("Origin")
                ?.split(',')
                ?.contains("Library") == true

    fun plan(context: ChooseSingleEntityContext): ChooseSingleEntityPlan {
        val isLegendRule = context.sa?.api == ApiType.InternalLegendaryRule
        val isLearn = context.sa?.api == ApiType.Learn
        val allOptionsAreCards =
            context.candidateRefs.size == context.optionCount &&
                context.candidateRefs.all { it.kind == PromptCandidateKind.Card }
        val allOptionsArePlayers =
            context.candidateRefs.size == context.optionCount &&
                context.candidateRefs.all { it.kind == PromptCandidateKind.Player }
        val resolutionInput =
            resolutionRouteInput(
                context.candidateRefs,
                context.optionCount,
                abilityShape(context.sa, context.definedLibraryReveal),
                context.allCandidatesProjectable,
            )
        val isSearch = isSearch(context, resolutionInput)
        val semantic =
            when {
                isLegendRule -> PromptSemantic.SelectNLegendRule
                isLearn -> PromptSemantic.LearnLesson
                isSearch -> PromptSemantic.Search
                context.sa?.api == ApiType.ManifestDread -> PromptSemantic.ManifestDread
                allOptionsArePlayers -> PromptSemantic.Generic
                else -> PromptSemantic.SelectNResolution
            }
        val route =
            when {
                context.sa?.isMutate == true -> ChooseSingleEntityRoutePolicy.MutateTopCard
                context.activeReveal && allOptionsAreCards -> ChooseSingleEntityRoutePolicy.ActiveReveal
                context.optionCount == 1 && !context.isOptional -> ChooseSingleEntityRoutePolicy.AutoReturnFirst
                else -> ChooseSingleEntityRoutePolicy.Prompt
            }

        return ChooseSingleEntityPlan(
            routePolicy = route,
            semantic = semantic,
            min = if (context.isOptional) 0 else 1,
            max = 1,
            candidateRefsPolicy =
                if (route == ChooseSingleEntityRoutePolicy.Prompt) {
                    if (semantic == PromptSemantic.SelectNResolution && !resolutionInput.isHiddenLibraryCardChoice) {
                        CandidateRefsPolicy.SelectableAndUnfilteredForResolution
                    } else {
                        CandidateRefsPolicy.Selectable
                    }
                } else {
                    CandidateRefsPolicy.None
                },
            sourceIdPolicy =
                if (isLearn || semantic == PromptSemantic.ManifestDread || resolutionInput.isHiddenLibraryCardChoice) {
                    SourceIdPolicy.HostCard
                } else {
                    SourceIdPolicy.None
                },
            isSearch = isSearch,
            isLearn = isLearn,
            isLegendRule = isLegendRule,
            resolutionRouteInput = resolutionInput.takeIf { semantic == PromptSemantic.SelectNResolution },
        )
    }

    private fun isSearch(
        context: ChooseSingleEntityContext,
        input: ResolutionRouteInput,
    ): Boolean =
        !context.definedLibraryReveal &&
            isLibrarySearchAbility(context.sa) &&
            (input.isCompleteLibraryCardChoice || isDelayedLibrarySearch(context, input))

    private fun abilityShape(
        sa: SpellAbility?,
        definedLibraryReveal: Boolean,
    ): ResolutionAbilityShape =
        when {
            definedLibraryReveal -> ResolutionAbilityShape.LibraryChoice
            sa?.api == ApiType.Dig -> ResolutionAbilityShape.Dig
            SpellAbilityShapes.playsCardsItIdentified(sa) -> ResolutionAbilityShape.LibraryChoice
            SpellAbilityShapes.isLibrarySplitToHand(sa) -> ResolutionAbilityShape.LibrarySplit
            SpellAbilityShapes.isLibraryChoiceWithoutSearch(sa) -> ResolutionAbilityShape.LibraryChoice
            else -> ResolutionAbilityShape.Other
        }
}

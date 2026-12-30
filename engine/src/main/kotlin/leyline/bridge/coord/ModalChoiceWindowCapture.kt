package leyline.bridge.coord

import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.spellability.AbilitySub
import forge.game.spellability.SpellAbility
import leyline.bridge.handoff.ModalChoiceAiContext
import leyline.bridge.handoff.ModalChoiceOptionValue
import leyline.bridge.handoff.ModalChoiceWindowValue
import leyline.bridge.handoff.ModeBudget
import leyline.bridge.handoff.PromptOptionGap
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.handoff.recordOptionGap
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.bridge.types.copiedFaceName
import leyline.bridge.types.copyChain
import leyline.bridge.types.manaTokensToPairs
import leyline.game.data.ModalAbilityInfo
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/** Engine-thread capture for one immutable modal choice window. */
internal class ModalChoiceWindowCapture(
    private val owner: MatchCutCoordinator,
    private val seatId: SeatId = owner.humanSeat,
) {
    data class Initial(
        val value: ModalChoiceWindowValue,
        val handlesByOptionIndex: Map<Int, AbilitySub>,
        val aiContext: ModalChoiceAiContext,
    )

    /**
     * True when the source card's client modal ability lists one mode per option of
     * [sourceAbility]. The repository answers with the card's first modal ability, so a
     * list of another length belongs to a different ability of the same card. Against the
     * Forge catalog, every client card with modal rows has a Forge choice list of that exact
     * length, and the only prompting choice that differs is another ability's choice.
     * A choice that follows another choice in the same ability (Davriel, Soul Broker's
     * condition after its offer) is not the listed modal ability, even with the same count.
     */
    fun identifiesModes(
        possible: List<AbilitySub>,
        sourceCard: Card,
        sourceAbility: SpellAbility,
    ): Boolean {
        val childGrpIds = modalOptions(sourceCard)?.childGrpIds ?: return false
        val fullList = sourceAbility.getAdditionalAbilityList("Choices")
        val options = fullList ?: possible
        return childGrpIds.size == options.size &&
            (fullList == null || fullList.containsAll(possible)) &&
            generateSequence(sourceAbility.parent) { it.parent }.none { it.hasParam("Choices") }
    }

    /**
     * The client modal ability of [sourceCard]. A copy that keeps its own name, such as one
     * made by an effect that sets a new name, has its own grpId but the copied card's modes:
     * when a card's grpId lists none, the face it copied answers. The card it copied may
     * since have become a copy of something else, so it is asked only when the picture names no
     * printed face, and only while it still shows that picture. The copy's ability rows have no such lookup yet: they come from
     * the copied card as it is now (`copiedCardRow` in `AbilityRegistry.kt`).
     */
    private fun modalOptions(sourceCard: Card): ModalAbilityInfo? {
        val cards = owner.bridge.cardRepository
        return owner.bridge.cardGrpId(sourceCard)?.let(cards::lookupModalOptions)
            ?: copiedGrpIds(sourceCard).firstNotNullOfOrNull(cards::lookupModalOptions)
    }

    private fun copiedGrpIds(sourceCard: Card): Sequence<Int> {
        val cards = owner.bridge.cardRepository
        val picture = sourceCard.currentState.imageKey
        val face =
            sourceCard.copiedFaceName()
                ?: return sourceCard
                    .copyChain()
                    .filter { it.currentState.imageKey == picture }
                    .mapNotNull(owner.bridge::cardGrpId)
        return sequenceOf(cards::findGrpIdByName, cards::findGrpIdByNameAnyFace).mapNotNull { it(face) }
    }

    /** A choice of the ability's own modes, not a vote or an effect choice made while it resolves. */
    private fun isModeChoice(
        semantic: PromptSemantic,
        sourceAbility: SpellAbility,
    ): Boolean =
        semantic != PromptSemantic.VoteChoice &&
            sourceAbility.api != ApiType.GenericChoice &&
            sourceAbility.api != ApiType.VillainousChoice

    /** A mode choice may be cancelled only by the player casting or activating; triggers, votes and effect choices may not. */
    fun mayCancel(
        semantic: PromptSemantic,
        sourceAbility: SpellAbility,
    ): Boolean =
        isModeChoice(semantic, sourceAbility) &&
            // A triggered ability's modes are chosen as it goes on the stack and can't be declined;
            // one that may choose nothing says so with a zero minimum, not with cancel.
            !sourceAbility.isTrigger &&
            sourceAbility.activatingPlayer == owner.bridge.getPlayer(seatId)

    fun capture(
        request: PromptRequest,
        possible: List<AbilitySub>,
        sourceCard: Card,
        sourceAbility: SpellAbility,
    ): Initial {
        check(request.route is ResolvedPromptRoute.ModalChoice) { "ModalChoice route required" }
        check(possible.isNotEmpty()) { "ModalChoice requires at least one possible option" }
        check(request.options.size == possible.size) { "ModalChoice labels must match Forge handles" }
        check(request.min in 0..request.max) { "Invalid ModalChoice cardinality" }
        check(request.defaultIndex in possible.indices) { "Invalid ModalChoice default option" }

        val sourceForgeCardId = ForgeCardId(sourceCard.id)
        // A copy without a row of its own still shows the modes of the card it copies.
        val sourceCardGrpId = owner.bridge.cardGrpId(sourceCard) ?: 0
        if (sourceCardGrpId == 0) {
            owner.bridge.promptBridge(seatId).recordOptionGap(request, PromptOptionGap.MissingLabel, emptyList())
        }
        val modalInfo =
            modalOptions(sourceCard)
                ?: error("ModalChoice source card grpId=$sourceCardGrpId has no modal options")
        val fullList = sourceAbility.getAdditionalAbilityList("Choices")
        val possibleSet = possible.toSet()
        val possibleOptions =
            possible.mapIndexed { optionIndex, sub ->
                val fullIndex =
                    if (fullList == null) {
                        optionIndex
                    } else {
                        fullList.indexOf(sub).also { index ->
                            check(index >= 0) { "ModalChoice option is not present in Forge Choices" }
                        }
                    }
                check(fullIndex in modalInfo.childGrpIds.indices) {
                    "ModalChoice option index=$fullIndex is outside child grpId list"
                }
                ModalChoiceOptionValue(
                    fullIndex = fullIndex,
                    grpId = modalInfo.childGrpIds[fullIndex],
                    cost = parseModeCost(sub.getParam("ModeCost")),
                    weight = ModeBudget.weight(sub),
                )
            }
        val excludedOptions =
            fullList
                ?.mapIndexedNotNull { fullIndex, sub ->
                    if (sub in possibleSet) return@mapIndexedNotNull null
                    ModalChoiceOptionValue(
                        fullIndex = fullIndex,
                        grpId = modalInfo.childGrpIds.getOrNull(fullIndex) ?: return@mapIndexedNotNull null,
                        cost = parseModeCost(sub.getParam("ModeCost")),
                        weight = ModeBudget.weight(sub),
                    )
                }.orEmpty()
        return Initial(
            ModalChoiceWindowValue(
                sourceForgeCardId = sourceForgeCardId,
                sourceCardGrpId = sourceCardGrpId,
                // A resolving trigger's request names its stack object.
                sourceForgeAbilityId = request.forgeAbilityId.takeIf { it != 0 } ?: sourceAbility.id,
                rootForgeAbilityId = sourceAbility.rootAbility.id,
                parentGrpId = modalInfo.parentGrpId,
                ctoGrpId = if (sourceAbility.isTrigger) modalInfo.parentGrpId else sourceCardGrpId,
                ctoId = 2,
                min = request.min,
                max = request.max,
                defaultOptionIndex = request.defaultIndex,
                allowRepeat = request.allowRepeat,
                possible = possibleOptions,
                excluded = excludedOptions,
                triggered = sourceAbility.isTrigger,
                isVote = request.route.semantic == PromptSemantic.VoteChoice,
                allowCancel = mayCancel(request.route.semantic, sourceAbility),
                triggerModeChoice = sourceAbility.isTrigger && isModeChoice(request.route.semantic, sourceAbility),
                activationModeChoice =
                    sourceAbility.isActivatedAbility &&
                        !sourceAbility.isManaAbility() &&
                        sourceAbility === sourceAbility.rootAbility &&
                        isModeChoice(request.route.semantic, sourceAbility),
                budget = ModeBudget.of(sourceAbility),
                activatorSeatId = owner.bridge.seatOf(sourceAbility.activatingPlayer),
            ),
            handlesByOptionIndex = possible.indices.associateWith(possible::get),
            aiContext = ModalChoiceAiContext(sourceAbility, possible.toList(), possibleOptions.map { it.fullIndex }),
        )
    }

    private fun parseModeCost(text: String?): List<Pair<ManaColor, Int>> {
        if (text.isNullOrBlank()) return emptyList()
        val tokens = text.trim().split(Regex("\\s+"))
        val pairs = manaTokensToPairs(tokens)
        // A free mode states its cost as "0"; keep it as an explicit zero generic requirement.
        return if ("0" in tokens && pairs.none { it.first == ManaColor.Generic }) listOf(ManaColor.Generic to 0) + pairs else pairs
    }
}

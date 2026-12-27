package leyline.game.mapping

import forge.card.MagicColor
import forge.card.mana.ManaCost
import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardUtil
import forge.game.cost.CostPayment
import forge.game.cost.CostTap
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import leyline.bridge.ActionAvailability
import leyline.bridge.ActionManaCosts
import leyline.bridge.OfferAccounting
import leyline.bridge.OfferSuppression
import leyline.bridge.canActivate
import leyline.bridge.getNonManaActivatedAbilities
import leyline.bridge.getPlayableManaAbilities
import leyline.bridge.perTurnActivationLimit
import leyline.bridge.reflectsSacrificedMana
import leyline.game.data.BasicLandAbilities
import leyline.game.data.CardData
import leyline.game.snapshot.ActivatedAbilityOccurrence
import leyline.game.state.AbilityIdentityLedger
import leyline.game.state.AbilityRegistry
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AutoTapSolution
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ManaColorCount
import wotc.mtgo.gre.external.messaging.Messages.ManaInfo
import wotc.mtgo.gre.external.messaging.Messages.ManaPaymentOption
import wotc.mtgo.gre.external.messaging.Messages.ManaSelection
import wotc.mtgo.gre.external.messaging.Messages.ManaSelectionOption
import wotc.mtgo.gre.external.messaging.Messages.ManaSpecType
import wotc.mtgo.gre.external.messaging.Messages.SelectionValidationType

/**
 * Emits activated-action families after [ActionMapper] selects eligible sources.
 *
 * Every `Activate` offer names its source (`grpId`, and `facetId` the source's
 * instance), whatever zone the source is in, and an affordable one carries
 * `shouldStop` (protocol: Activate.source-identity). Mana abilities keep their
 * predictive mana options and unique ability ids in this seam.
 */
internal object ActivatedActionEmitter {
    private const val INITIAL_MANA_ID = 10
    private val log = LoggerFactory.getLogger(ActivatedActionEmitter::class.java)

    data class ManaAction(
        val action: Action,
        val abilityIndex: Int,
        val ability: SpellAbility,
    )

    @Suppress("LongParameterList")
    fun emitPlayableNonManaActivatedAbilities(
        inactiveActions: MutableList<Action>,
        card: Card,
        player: Player,
        instanceId: () -> Int,
        grpId: (Card) -> Int,
        cardData: (Int) -> CardData?,
        abilityRegistryLookup: (Card, CardData?) -> AbilityRegistry?,
        missingRowLedger: AbilityIdentityLedger? = null,
        autoTapSolution: (SpellAbility, ManaCost) -> AutoTapSolution? = { _, _ -> null },
        skipSpecialTurnFaceUp: Boolean = false,
        onActive: (Action, Int, SpellAbility, Int) -> Unit,
        abilities: List<SpellAbility> = getNonManaActivatedAbilities(card, player),
        occurrences: List<ActivatedAbilityOccurrence> = emptyList(),
        onInactive: (SpellAbility) -> Unit = {},
        forbiddenBy: (SpellAbility) -> Int? = { null },
    ) {
        for ((abilityIndex, ability) in abilities.withIndex()) {
            val source = if (ability.canActivate()) null else forbiddenBy(ability) ?: continue
            if (skipSpecialTurnFaceUp && ability.isTurnFaceUp) continue
            val canPay = source == null && ActionAvailability.canExecute(ability, player)
            val abilityCost = CastDisplayCost.of(ability, player) ?: ability.payCosts?.totalMana
            val autoTap =
                if (canPay && abilityCost != null && !abilityCost.isNoCost) {
                    autoTapSolution(ability, abilityCost)
                } else {
                    null
                }
            val actionInstanceId = instanceId()
            val actionGrpId = grpId(card)
            val occurrence = occurrences.getOrNull(abilityIndex)?.takeIf { matches(it, abilityIndex, ability) }
            val identity =
                if (occurrence == null) {
                    AbilityRegistry.resolveActivated(
                        card,
                        ability,
                        { cardData(grpId(it)) },
                        abilityRegistryLookup,
                        missingRowLedger = missingRowLedger,
                    )
                } else {
                    null
                }
            val abilityGrpId = occurrence?.abilityGrpId ?: checkNotNull(identity).abilityGrpId
            val action =
                buildActivatedAbilityAction(
                    instanceId = actionInstanceId,
                    grpId = actionGrpId,
                    abilityGrpId = AbilityRegistry.activationOfferGrpId(ability, abilityGrpId),
                    uniqueAbilityId = occurrence?.uniqueAbilityId ?: identity?.uniqueAbilityId,
                    maxActivations = ability.perTurnActivationLimit(),
                    abilityCost = abilityCost,
                    autoTapSolution = autoTap,
                    canPay = canPay,
                )
            if (canPay) {
                onActive(action, abilityIndex, ability, abilityGrpId)
            } else {
                inactiveActions.add(if (source == null) action else action.toBuilder().setDisqualifyingSourceId(source).build())
                onInactive(ability)
            }
        }
    }

    /** A planned handle names this offer only when it was planned for the same ability; otherwise resolve afresh. */
    private fun matches(
        occurrence: ActivatedAbilityOccurrence,
        abilityIndex: Int,
        ability: SpellAbility,
    ): Boolean {
        val definitionId = generateSequence(ability) { it.originalAbility }.last().definitionId
        val same = occurrence.abilityIndex == abilityIndex && occurrence.definitionId == definitionId
        if (!same) log.warn("planned occurrence for activation definition {} does not match offer {}", definitionId, abilityIndex)
        return same
    }

    @Suppress("LongParameterList")
    fun buildActivatedAbilityAction(
        instanceId: Int,
        grpId: Int,
        abilityGrpId: Int,
        uniqueAbilityId: Int?,
        abilityCost: ManaCost?,
        maxActivations: Int? = null,
        autoTapSolution: AutoTapSolution? = null,
        canPay: Boolean,
    ): Action {
        val actionBuilder =
            Action
                .newBuilder()
                .setActionType(ActionType.Activate_add3)
                .setInstanceId(instanceId)
        actionBuilder
            .setGrpId(grpId)
            .setFacetId(instanceId)
        if (abilityGrpId > 0) actionBuilder.setAbilityGrpId(abilityGrpId)
        uniqueAbilityId?.let(actionBuilder::setUniqueAbilityId)
        maxActivations?.takeIf { it > 0 }?.let(actionBuilder::setMaxActivations)
        if (canPay) {
            actionBuilder.setShouldStop(ShouldStopEvaluator.shouldStop(ActionType.Activate_add3))
        }
        if (abilityCost != null && !abilityCost.isNoCost) {
            ActionManaCosts.addManaCostFromForge(abilityCost, actionBuilder, abilityGrpId)
        }
        autoTapSolution?.let(actionBuilder::setAutoTapSolution)
        return actionBuilder.build()
    }

    fun buildActivateManaAction(
        card: Card,
        instanceId: Int,
        grpId: Int,
        cardDataLookup: (Card) -> CardData?,
        abilityRegistryLookup: (Card, CardData?) -> AbilityRegistry?,
    ): List<Action> = buildActivateManaActions(card, instanceId, grpId, cardDataLookup, abilityRegistryLookup).map { it.action }

    /** Mana abilities that collapse into another ability's action are the same action. */
    private fun suppressCollapsedManaAbilities(
        abilities: List<SpellAbility>,
        distinct: List<IndexedValue<SpellAbility>>,
        accounting: OfferAccounting,
    ) {
        val kept = distinct.mapTo(mutableSetOf()) { it.index }
        abilities.withIndex().filter { it.index !in kept }.forEach { accounting.suppress(it.value, OfferSuppression.SameAction) }
    }

    fun buildActivateManaActions(
        card: Card,
        instanceId: Int,
        grpId: Int,
        cardDataLookup: (Card) -> CardData?,
        abilityRegistryLookup: (Card, CardData?) -> AbilityRegistry?,
        abilities: List<SpellAbility> = getPlayableManaAbilities(card, card.controller),
        accounting: OfferAccounting? = null,
    ): List<ManaAction> {
        val distinct = distinctManaAbilities(card, abilities)
        accounting?.let { suppressCollapsedManaAbilities(abilities, distinct, it) }
        return distinct.mapNotNull { (abilityIndex, sa) ->
            val reflectsSacrifice = sa.reflectsSacrificedMana()
            if (reflectsSacrifice && !CostPayment.canPayAdditionalCosts(sa.payCosts, sa, false)) {
                accounting?.suppress(sa, OfferSuppression.NotPlayableNow)
                return@mapNotNull null
            }
            val basicLandAbilityGrpId = basicLandAbilityGrpId(card, sa)
            val identity = AbilityRegistry.resolveActivated(card, sa, cardDataLookup, abilityRegistryLookup, basicLandAbilityGrpId)
            val abilityGrpId = identity.abilityGrpId
            val colors =
                (if (reflectsSacrifice || defersManaChoice(sa)) emptyList() else offeredManaColors(sa))
                    ?: return@mapNotNull null.also { accounting?.unaccounted(sa, "the ability names no colour it can make") }

            val actionBuilder =
                Action
                    .newBuilder()
                    .setActionType(ActionType.ActivateMana)
                    .setInstanceId(instanceId)
                    .setGrpId(grpId)
                    .setFacetId(instanceId)
                    .setIsBatchable(isBatchable(card, sa, predictsMana = colors.isNotEmpty()))
            if (abilityGrpId != 0) actionBuilder.setAbilityGrpId(abilityGrpId)
            identity.uniqueAbilityId?.let(actionBuilder::setUniqueAbilityId)
            sa.perTurnActivationLimit()?.takeIf { it > 0 }?.let(actionBuilder::setMaxActivations)
            actionBuilder.addManaActivationFee(sa)

            val fixedMana = if (colors.isEmpty()) emptyList() else fixedManaProduced(sa)
            if (fixedMana.size > 1) {
                // An ability that makes all of its mana at once offers that mana as one option, not a color choice.
                val counts = fixedMana.groupingBy { it }.eachCount()
                val option = ManaPaymentOption.newBuilder()
                val selected = ManaSelectionOption.newBuilder()
                for ((idx, entry) in counts.entries.withIndex()) {
                    val manaInfo =
                        ManaInfo
                            .newBuilder()
                            .setManaId(INITIAL_MANA_ID + idx)
                            .setColor(entry.key)
                            .setSrcInstanceId(instanceId)
                            .addSpecs(ManaInfo.Spec.newBuilder().setType(ManaSpecType.Predictive))
                            .setAbilityGrpId(abilityGrpId)
                            .setCount(entry.value)
                    if (card.type.isSnow) {
                        manaInfo.addSpecs(ManaInfo.Spec.newBuilder().setType(ManaSpecType.FromSnow))
                    }
                    option.addMana(manaInfo)
                    selected.addMana(ManaColorCount.newBuilder().setColor(entry.key).setCount(entry.value))
                }
                actionBuilder.addManaPaymentOptions(option)
                actionBuilder.addManaSelections(
                    ManaSelection
                        .newBuilder()
                        .setInstanceId(instanceId)
                        .setAbilityGrpId(abilityGrpId)
                        .addOptions(selected),
                )
                return@mapNotNull ManaAction(actionBuilder.build(), abilityIndex, sa)
            }

            // Each colour option of an "add N mana of any one color" ability carries all N mana.
            val count = chosenColorAmount(sa)
            for ((idx, manaColor) in colors.withIndex()) {
                val manaInfo =
                    ManaInfo
                        .newBuilder()
                        .setManaId(INITIAL_MANA_ID + idx)
                        .setColor(manaColor)
                        .setSrcInstanceId(instanceId)
                        .addSpecs(ManaInfo.Spec.newBuilder().setType(ManaSpecType.Predictive))
                        .setAbilityGrpId(abilityGrpId)
                        .setCount(count)
                if (card.type.isSnow) {
                    manaInfo.addSpecs(ManaInfo.Spec.newBuilder().setType(ManaSpecType.FromSnow))
                }
                actionBuilder.addManaPaymentOptions(
                    ManaPaymentOption.newBuilder().addMana(manaInfo),
                )
            }

            if (colors.isNotEmpty()) {
                val selection =
                    ManaSelection
                        .newBuilder()
                        .setInstanceId(instanceId)
                        .setAbilityGrpId(abilityGrpId)
                        .setSelectionCount(1)
                        .setValidationType(SelectionValidationType.NonRepeatable)
                for (manaColor in colors) {
                    selection.addOptions(
                        ManaSelectionOption
                            .newBuilder()
                            .setSelectedColor(manaColor)
                            .addMana(
                                ManaColorCount.newBuilder().setColor(manaColor).setCount(count),
                            ),
                    )
                }
                actionBuilder.addManaSelections(selection)
            }

            ManaAction(actionBuilder.build(), abilityIndex, sa)
        }
    }

    /**
     * Build the inactive mana-action rail for a tapped or explicitly prohibited source.
     *
     * Inactive mana actions identify the source and ability but deliberately
     * omit payment options and selections: the client only needs enough shape
     * to render the source as unavailable.
     */
    fun buildInactiveActivateManaActions(
        card: Card,
        instanceId: Int,
        grpId: Int,
        cardDataLookup: (Card) -> CardData?,
        abilityRegistryLookup: (Card, CardData?) -> AbilityRegistry?,
        onInactive: (SpellAbility) -> Unit,
        includeUnattributed: Boolean,
        forbiddenBy: (SpellAbility) -> Int?,
    ): List<Action> =
        distinctManaAbilities(card, card.manaAbilities)
            .mapNotNull { (_, sa) ->
                sa.setActivatingPlayer(card.controller)
                if (sa.canActivate()) return@mapNotNull null
                val source = forbiddenBy(sa)
                if (source == null && !includeUnattributed) return@mapNotNull null
                val action = buildInactiveActivateManaAction(card, sa, instanceId, grpId, cardDataLookup, abilityRegistryLookup, onInactive)
                if (source == null) action else action.toBuilder().setDisqualifyingSourceId(source).build()
            }

    /** The same minimal inactive shape for one ability, such as a playable one whose cost cannot be paid. */
    fun buildInactiveActivateManaAction(
        card: Card,
        sa: SpellAbility,
        instanceId: Int,
        grpId: Int,
        cardDataLookup: (Card) -> CardData?,
        abilityRegistryLookup: (Card, CardData?) -> AbilityRegistry?,
        onInactive: (SpellAbility) -> Unit = {},
    ): Action {
        val basicLandAbilityGrpId = basicLandAbilityGrpId(card, sa)
        val identity = AbilityRegistry.resolveActivated(card, sa, cardDataLookup, abilityRegistryLookup, basicLandAbilityGrpId)
        val abilityGrpId = identity.abilityGrpId
        val actionBuilder =
            Action
                .newBuilder()
                .setActionType(ActionType.ActivateMana)
                .setInstanceId(instanceId)
                .setGrpId(grpId)
                .setFacetId(instanceId)
        actionBuilder
            .apply {
                if (abilityGrpId != 0) setAbilityGrpId(abilityGrpId)
                identity.uniqueAbilityId?.let(::setUniqueAbilityId)
            }
        actionBuilder.addManaActivationFee(sa)
        onInactive(sa)
        return actionBuilder.build()
    }

    private fun Action.Builder.addManaActivationFee(sa: SpellAbility) {
        val player = sa.activatingPlayer ?: sa.hostCard.controller
        val fee = ActionManaCosts.computeEffectiveCost(sa, player) ?: return
        ActionManaCosts.addManaCostFromForge(fee, this, abilityGrpId)
    }

    /**
     * A mana ability is batchable when its mana can be predicted, unless its cost includes mana
     * (protocol: Activate_Mana, Offer), or its source is not on the battlefield, such as a card
     * that exiles itself from a hand or graveyard. Tap, sacrifice and life costs stay batchable.
     */
    private fun isBatchable(
        card: Card,
        sa: SpellAbility,
        predictsMana: Boolean,
    ): Boolean {
        val manaCost = sa.payCosts?.totalMana
        val costsMana = manaCost != null && !manaCost.isNoCost && !manaCost.isZero
        return predictsMana && !costsMana && card.isInZone(ZoneType.Battlefield)
    }

    /** A granted mana ability is never the recipient's basic-land ability, whatever subtypes the recipient has. */
    fun basicLandAbilityGrpId(
        card: Card,
        ability: SpellAbility,
    ): Int =
        BasicLandAbilities.byTypeDerivedManaAbility(card, ability)
            ?: BasicLandAbilities.byForgeSubtypeNames(card.type.subtypes)?.takeIf { ability.isIntrinsic }
            ?: 0

    private fun distinctManaAbilities(
        card: Card,
        abilities: Iterable<SpellAbility>,
    ): List<IndexedValue<SpellAbility>> {
        val all = abilities.toList()
        return all.withIndex().filterNot { (_, candidate) ->
            isGeneratedBasicManaAbility(card, candidate) &&
                all.any { existing ->
                    existing !== candidate &&
                        !isGeneratedBasicManaAbility(card, existing) &&
                        equivalentBasicManaExecution(existing, candidate)
                }
        }
    }

    private fun isGeneratedBasicManaAbility(
        card: Card,
        ability: SpellAbility,
    ): Boolean =
        BasicLandAbilities.byTypeDerivedManaAbility(card, ability) != null &&
            ability.getOriginalParam("Cost") == "T" &&
            producedManaColors(ability).singleOrNull() != null &&
            ability.payCosts.costParts.size == 1 &&
            ability.payCosts.hasOnlySpecificCostType(CostTap::class.java) &&
            ability.subAbility == null &&
            ability.additionalAbilities.isEmpty() &&
            ability.additionalAbilityLists.isEmpty()

    private fun equivalentBasicManaExecution(
        existing: SpellAbility,
        generated: SpellAbility,
    ): Boolean =
        existing.api == generated.api &&
            producedManaColors(existing) == producedManaColors(generated) &&
            existing.payCosts.costParts.map { it.javaClass to it.toString() } ==
            generated.payCosts.costParts.map { it.javaClass to it.toString() } &&
            existing.mapParams.withoutSecondaryMarker() == generated.mapParams.withoutSecondaryMarker() &&
            existing.originalMapParams.withoutSecondaryMarker() == generated.originalMapParams.withoutSecondaryMarker() &&
            existing.sVars == generated.sVars &&
            existing.subAbility == null &&
            existing.additionalAbilities.isEmpty() &&
            existing.additionalAbilityLists.isEmpty()

    private fun Map<String, String>.withoutSecondaryMarker(): Map<String, String> = this - "Secondary"

    /** Every mana a fixed-output ability makes, such as `{W}{B}` for a Signet; empty when it chooses its color. */
    private fun fixedManaProduced(sa: SpellAbility): List<ManaColor> =
        ActionManaCosts.fixedManaTokens(sa)?.mapNotNull(ActionManaCosts::producedToManaColor).orEmpty()

    private fun defersManaChoice(sa: SpellAbility): Boolean {
        // A one-color prediction cannot represent an allocation across multiple mana units.
        // Forge requests those colors during resolution through specifyManaCombo.
        val allocatesMana =
            sa.manaPart?.isComboMana == true &&
                !sa.hasParam("Each") &&
                AbilityUtils.calculateAmount(sa.hostCard, sa.getParamOrDefault("Amount", "1"), sa) > 1
        return sa.manaPart?.isSpecialMana == true ||
            (sa.manaPart == null && sa.allManaParts.isNotEmpty()) ||
            allocatesMana
    }

    /**
     * How many mana of the one chosen color an activation makes, such as three for Gilded Lotus or for
     * Incubation Druid with a +1/+1 counter. One for an ability that allocates its mana across colors.
     */
    private fun chosenColorAmount(sa: SpellAbility): Int {
        if (sa.api != ApiType.ManaReflected && sa.manaPart?.isComboMana != false) return 1
        return AbilityUtils.calculateAmount(sa.hostCard, sa.getParamOrDefault("Amount", "1"), sa).coerceAtLeast(1)
    }

    fun producedManaColors(sa: SpellAbility): List<ManaColor> = offeredManaColors(sa).orEmpty()

    /** Null when the output is unmapped; empty when a player can tap the source for zero mana. */
    private fun offeredManaColors(sa: SpellAbility): List<ManaColor>? {
        if (sa.api != ApiType.ManaReflected) return directManaColors(sa).takeIf { it.isNotEmpty() }
        val reflectable = CardUtil.getReflectableManaColors(sa)
        if (reflectable.isEmpty() && reflectsCurrentColors(sa)) return emptyList()
        return reflectable
            .map(MagicColor::toShortString)
            .mapNotNull(ActionManaCosts::producedToManaColor)
            .distinct()
            .takeIf { it.isNotEmpty() }
    }

    // Tap-only color reflection reads current colors. Other reflection can read what was paid as a cost.
    private fun reflectsCurrentColors(sa: SpellAbility): Boolean =
        sa.getParam("ReflectProperty") == "Is" &&
            sa.payCosts.costParts.singleOrNull() is CostTap &&
            sa.subAbility == null &&
            sa.additionalAbilities.isEmpty() &&
            sa.additionalAbilityLists.isEmpty()

    /** An unrestricted color choice publishes five colors, never generic or colorless mana. */
    private fun directManaColors(sa: SpellAbility): List<ManaColor> {
        val mana = sa.manaPart ?: return emptyList()
        // Asking Forge for special mana may update its express choice.
        if (mana.isSpecialMana) return emptyList()
        if (mana.origProduced == "Any") {
            return listOf(ManaColor.White_afc9, ManaColor.Blue_afc9, ManaColor.Black_afc9, ManaColor.Red_afc9, ManaColor.Green_afc9)
        }
        return mana
            .mana(sa)
            .split(" ")
            .mapNotNull(ActionManaCosts::producedToManaColor)
            .distinct()
    }
}

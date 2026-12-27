package leyline.game.annotations

import forge.game.CardTraitBase
import forge.game.ability.AbilityUtils
import forge.game.card.Card
import forge.game.card.CardLists
import forge.game.spellability.SpellAbility
import forge.game.trigger.Trigger
import forge.game.zone.ZoneType
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.game.state.AbilityRegistry

/**
 * Projects numeric `CheckSVar` comparisons whose live value is useful to the client.
 * Forge remains authoritative for both the count expression and comparison threshold.
 */
object AbilityWordValueRecognizers {
    private val COMPARISON_THRESHOLD = Regex("(?:GE|GT|LE|LT|EQ|NE)(\\d+)")

    private const val CASE_SOLVE_ABILITY = "Card.Self+!IsSolved"

    private enum class TraitKind {
        STATIC,
        TRIGGER,
    }

    private data class ValueFamily(
        val abilityWordName: String,
        val active: (Card) -> Boolean = { true },
        val matches: (TraitKind, CardTraitBase, String, String) -> Boolean,
    )

    private val families =
        listOf(
            ValueFamily("ToSolveCondition") { kind, trait, _, _ ->
                kind == TraitKind.TRIGGER &&
                    trait.getParam("Mode") == "Phase" &&
                    trait.getParam("Phase") == "End of Turn" &&
                    trait.getParam("IsPresent") == CASE_SOLVE_ABILITY
            },
            ValueFamily("Devotion") { kind, trait, expression, comparator ->
                kind == TraitKind.STATIC &&
                    trait.getParam("Mode") == "Continuous" &&
                    (trait.getParam("Affected") == "Card.Self" || trait.getParam("AffectedDefined") == "Self") &&
                    expression.startsWith("Count\$Devotion.") &&
                    comparator == "LT5"
            },
            ValueFamily("Descend") { kind, trait, expression, comparator ->
                kind == TraitKind.TRIGGER &&
                    trait.getParam("Mode") == "Phase" &&
                    trait.getParam("Phase") == "Upkeep" &&
                    expression == "Count\$ValidGraveyard Permanent.YouOwn" &&
                    comparator == "GE8"
            },
            ValueFamily("NumberOfSpellsCast") { kind, trait, expression, comparator ->
                kind == TraitKind.TRIGGER &&
                    trait.getParam("Mode") == "Phase" &&
                    trait.getParam("Phase") == "BeginCombat" &&
                    expression == "Count\$ThisTurnCast_Card.YouCtrl" &&
                    comparator == "GE2"
            },
            ValueFamily("NumberOfCreaturesDiedThisTurn") { kind, trait, expression, comparator ->
                kind == TraitKind.TRIGGER &&
                    trait.getParam("Mode") == "Phase" &&
                    trait.getParam("Phase") == "End of Turn" &&
                    expression == "Count\$ThisTurnEntered_Graveyard_from_Battlefield_Creature" &&
                    comparator == "GE2"
            },
        )

    private data class PresentFamily(
        val abilityWordName: String,
        val matches: (TraitKind, CardTraitBase, String, String) -> Boolean,
    )

    private val presentFamilies =
        listOf(
            PresentFamily("NumberOfEnchantmentYouControl") { kind, trait, restriction, comparator ->
                kind == TraitKind.STATIC &&
                    trait.getParam("Mode") == "Continuous" &&
                    trait.getParam("Affected") == "Creature.YouCtrl" &&
                    trait.getParam("AddKeyword") == "Flying & Vigilance" &&
                    restriction == "Enchantment.YouCtrl" &&
                    comparator == "GE7"
            },
        )

    fun scan(
        battlefieldCards: List<Card>,
        instanceIdResolver: (ForgeCardId) -> InstanceId,
        registryResolver: (Card) -> AbilityRegistry?,
    ): List<AbilityWordScanner.AbilityWordEntry> {
        val results = mutableListOf<AbilityWordScanner.AbilityWordEntry>()
        for (card in battlefieldCards) {
            val iid = instanceIdResolver(ForgeCardId(card.id)).value
            val registry by lazy { registryResolver(card) }

            for (staticAbility in card.staticAbilities.orEmpty()) {
                val projection = projection(card, staticAbility, TraitKind.STATIC) ?: continue
                results.add(
                    projection.toEntry(
                        iid = iid,
                        abilityGrpId = registry?.forStaticAbility(staticAbility.id),
                        forgeCardId = ForgeCardId(card.id),
                    ),
                )
            }
            for (ability in card.spellAbilities) {
                if (!ability.isActivatedAbility || !ability.isIntrinsic) continue
                val count = activationCount(card, ability) ?: continue
                val id = registry?.forSpellAbility(ability) ?: continue
                results.add(count.toEntry(iid, id, ForgeCardId(card.id)))
            }
            for (trigger in card.triggers.orEmpty()) {
                if (trigger.isIntrinsic) {
                    triggerCounts(card, trigger) { count ->
                        registry?.forTrigger(trigger.definitionId)?.let { id ->
                            results.add(count.toEntry(iid, id, ForgeCardId(card.id)))
                        }
                    }
                }
                val projection = projection(card, trigger, TraitKind.TRIGGER) ?: continue
                results.add(
                    projection.toEntry(
                        iid = iid,
                        abilityGrpId = registry?.forTrigger(trigger.id),
                        forgeCardId = ForgeCardId(card.id),
                    ),
                )
            }
        }
        return results
    }

    // protocol: AbilityWordActive.permanent-count
    // Match the operand of the live ability. A card can define unrelated X and Y values.
    private fun activationCount(
        card: Card,
        ability: SpellAbility,
    ): Projection? {
        val (operand, name) =
            when {
                ability.isManaAbility() && ability.amountExpression("Amount") == "Count\$Valid Halfling.YouCtrl" ->
                    "Amount" to "NumberOfHalflingsYouControl"
                ability.amountExpression("TokenAmount") == "Count\$Valid Enchantment.Legendary+YouCtrl" ->
                    "TokenAmount" to "NumberOfLegendaryEnchantmentsYouControl"
                else -> return null
            }
        return Projection(name, ability.countForController(card, operand))
    }

    private fun SpellAbility.countForController(
        card: Card,
        key: String,
    ): Int {
        // Offer enumeration can leave an old activator on the live trait. Forge otherwise falls
        // back to the host's controller. Copy only a stale context, preserving text changes and IDs.
        val controller = card.controller
        val context = if (activatingPlayer == null || activatingPlayer === controller) this else copy(card, controller, true)
        return AbilityUtils.calculateAmount(card, getParam(key), context)
    }

    private fun SpellAbility.amountExpression(key: String): String? {
        val operand = getParam(key) ?: return null
        return if (operand.startsWith("Count\$")) operand else getSVar(operand)
    }

    private inline fun triggerCounts(
        card: Card,
        trigger: Trigger,
        emit: (Projection) -> Unit,
    ) {
        val effect = trigger.overridingAbility ?: return
        if (trigger.getParam("Mode") == "SpellCast" &&
            trigger.getParam("ValidCard") == "Card.Self" &&
            effect.amountExpression("LifeAmount") == "Count\$Valid Permanent.Colorless+YouCtrl"
        ) {
            emit(Projection("NumberOfColorlessPermanents", effect.countForController(card, "LifeAmount")))
            return
        }
        if (trigger.getParam("Mode") != "Phase" ||
            trigger.getParam("Phase") != "End of Turn" ||
            trigger.getParam("ValidPlayer") != "You" ||
            !card.game.phaseHandler.isPlayerTurn(card.controller)
        ) {
            return
        }
        if (effect.amountExpression("TokenAmount") == "Count\$YouDescendedThisTurn") {
            emit(Projection("TimesDescendedThisTurn", card.controller.descended))
        }
        if (effect.amountExpression("CounterNum") == "Count\$LifeYouGainedThisTurn" &&
            effect.subAbility?.getParam("ValidTgts") == "Creature.cmcLEY+YouOwn" &&
            effect.getSVar("Y") == "Count\$LifeYouLostThisTurn"
        ) {
            emit(Projection("LifeGainedThisTurn", card.controller.lifeGainedThisTurn))
            emit(Projection("LifeLostThisTurn", card.controller.lifeLostThisTurn))
        }
    }

    private data class Projection(
        val abilityWordName: String,
        val value: Int,
        val threshold: Int? = null,
    ) {
        fun toEntry(
            iid: Int,
            abilityGrpId: Int?,
            forgeCardId: ForgeCardId,
        ) = AbilityWordScanner.AbilityWordEntry(
            instanceId = iid,
            forgeCardId = forgeCardId,
            abilityWordName = abilityWordName,
            value = value,
            threshold = threshold,
            abilityGrpId = abilityGrpId?.takeIf { it > 0 },
        )
    }

    private fun projection(
        card: Card,
        trait: CardTraitBase,
        kind: TraitKind,
    ): Projection? = checkSVarProjection(card, trait, kind) ?: presentProjection(card, trait, kind)

    private fun checkSVarProjection(
        card: Card,
        trait: CardTraitBase,
        kind: TraitKind,
    ): Projection? {
        val checkSVar = trait.getParam("CheckSVar") ?: return null
        val expression = trait.getSVar(checkSVar)
        val comparator = trait.getParamOrDefault("SVarCompare", "GE1")
        val family = families.firstOrNull { it.matches(kind, trait, expression, comparator) } ?: return null
        if (!family.active(card)) return null
        val threshold = comparisonThreshold(comparator) ?: return null
        val value = AbilityUtils.calculateAmount(card, checkSVar, trait)
        return Projection(family.abilityWordName, value, threshold)
    }

    private fun presentProjection(
        card: Card,
        trait: CardTraitBase,
        kind: TraitKind,
    ): Projection? {
        val restriction = trait.getParam("IsPresent") ?: return null
        val comparator = trait.getParamOrDefault("PresentCompare", "GE1")
        val family = presentFamilies.firstOrNull { it.matches(kind, trait, restriction, comparator) } ?: return null
        val threshold = comparisonThreshold(comparator) ?: return null
        val value =
            CardLists.getValidCardCount(
                card.game.getCardsIn(ZoneType.Battlefield),
                restriction,
                card.controller,
                card,
                trait,
            )
        return Projection(family.abilityWordName, value, threshold)
    }

    private fun comparisonThreshold(comparator: String): Int? =
        COMPARISON_THRESHOLD
            .matchEntire(comparator)
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
}

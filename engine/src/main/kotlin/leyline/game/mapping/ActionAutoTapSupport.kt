package leyline.game.mapping

import forge.ai.ComputerUtilMana
import forge.card.mana.ManaCost
import forge.game.GameActionUtil
import forge.game.mana.ManaCostBeingPaid
import forge.game.spellability.SpellAbility
import leyline.bridge.ActionManaCosts
import leyline.bridge.NonInteractiveScope
import leyline.game.state.AbilityRegistry
import wotc.mtgo.gre.external.messaging.Messages.AutoTapAction
import wotc.mtgo.gre.external.messaging.Messages.AutoTapSolution
import wotc.mtgo.gre.external.messaging.Messages.ManaInfo
import wotc.mtgo.gre.external.messaging.Messages.ManaPaymentOption
import wotc.mtgo.gre.external.messaging.Messages.ManaSpecType

/**
 * Builds an offer's `autoTapSolution`: the payment the server makes for the offer's displayed
 * cost if the state does not change before the player pays.
 *
 * The solution is a translation of Forge's payment plan ([ComputerUtilMana.getManaPaymentPlan]):
 * each activation Forge would make, with the mana ability and the mana Forge predicts it makes.
 * Do not give it a source choice, colour choice or cost arithmetic of its own; where the solution
 * looks wrong, Forge's plan is wrong, and the fix belongs in Forge.
 *
 * Client-visible details: predictive mana ids start at 10, snow sources carry `FromSnow`, and each
 * activation states all the mana it makes, one [ManaInfo] per colour.
 */
internal object ActionAutoTapSupport {
    private const val INITIAL_MANA_ID = 10

    /**
     * The solution for paying [displayedCost] for [ability], or null when Forge's plan cannot pay it
     * or taps nothing. An unchosen X counts at its smallest legal value, set before Forge's cost
     * adjustment so a reducer takes off what it would at that X.
     */
    fun build(
        ability: SpellAbility,
        displayedCost: ManaCost,
        context: ActionBuildContext,
    ): AutoTapSolution? {
        val player = context.player
        val cost =
            if (displayedCost.countX() > 0 && ability.xManaCostPaid == null && ActionManaCosts.minimumX(ability) > 0) {
                ActionManaCosts.computeEffectiveCost(ability, player, minimumX = true) ?: displayedCost
            } else {
                displayedCost
            }
        val activatingPlayer = ability.activatingPlayer
        if (activatingPlayer == null) ability.setActivatingPlayer(player)
        val plan =
            try {
                // As execution does: hybrid Phyrexian symbols the sources can't also pay go to life first.
                val toPay = ManaCostBeingPaid(cost)
                val hybridPhyrexian = ActionManaCosts.payHybridPhyrexianWithLifeWhereNeeded(toPay, ability, player, false)
                // A plan Forge throws on gives an offer without a solution, as affordability offers it.
                ActionManaCosts.affordabilityProbe(
                    probe = {
                        ActionManaCosts.preservingPaymentProbeState(ability, player) {
                            NonInteractiveScope.bestEffort {
                                if (hybridPhyrexian == null) {
                                    ComputerUtilMana.getManaPaymentPlan(toPay, ability, player, false)
                                } else {
                                    ActionManaCosts.withoutPhyrexianLife(ability) {
                                        ComputerUtilMana.getManaPaymentPlan(toPay, ability, player, false)
                                    }
                                }
                            }
                        }
                    },
                    fallback = { null },
                )
            } finally {
                if (activatingPlayer == null) ability.setActivatingPlayer(null)
            }
        // A cost that needs no source, such as {X} or Phyrexian symbols left to life, has no solution.
        return plan?.takeIf { it.isNotEmpty() }?.let { translate(it, context) }
    }

    private fun translate(
        plan: List<ComputerUtilMana.PaymentStep>,
        context: ActionBuildContext,
    ): AutoTapSolution {
        val builder = AutoTapSolution.newBuilder()
        var manaId = INITIAL_MANA_ID
        for (step in plan) {
            val source = step.ability().hostCard
            val instanceId = context.instanceId(source)
            val abilityGrpId =
                AbilityRegistry
                    .resolveSpellAbility(
                        step.ability(),
                        { context.cardData(context.grpId(it)) },
                        context::abilityRegistry,
                    )?.abilityGrpId ?: ActivatedActionEmitter.basicLandAbilityGrpId(source, step.ability())
            val payment = ManaPaymentOption.newBuilder()
            val produced =
                step
                    .produced()
                    .split(" ")
                    // Forge spells mana a snow source pays a {S} with as "S"; the mana is what the ability makes.
                    .flatMap { if (it == "S") GameActionUtil.generatedTotalMana(step.ability()).split(" ") else listOf(it) }
                    .mapNotNull { ActionManaCosts.producedToManaColor(it) }
                    .groupingBy { it }
                    .eachCount()
            for ((color, count) in produced) {
                val mana =
                    ManaInfo
                        .newBuilder()
                        .setManaId(manaId++)
                        .setColor(color)
                        .setSrcInstanceId(instanceId)
                        .addSpecs(ManaInfo.Spec.newBuilder().setType(ManaSpecType.Predictive))
                        .setAbilityGrpId(abilityGrpId)
                        .setCount(count)
                if (source.isSnow) mana.addSpecs(ManaInfo.Spec.newBuilder().setType(ManaSpecType.FromSnow))
                payment.addMana(mana)
            }
            builder.addAutoTapActions(
                AutoTapAction
                    .newBuilder()
                    .setInstanceId(instanceId)
                    .setAbilityGrpId(abilityGrpId)
                    .setManaPaymentOption(payment),
            )
        }
        return builder.build()
    }
}

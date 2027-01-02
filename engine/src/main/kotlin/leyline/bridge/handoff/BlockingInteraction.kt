package leyline.bridge.handoff

import leyline.bridge.types.ForgeCardId
import wotc.mtgo.gre.external.messaging.Messages.CardMechanicType
import kotlin.ConsistentCopyVisibility

/** Immutable engine-thread request presented before a blocking interaction waits. */
sealed interface BlockingInteraction {
    data class CardName(
        val sourceId: ForgeCardId,
        val instruction: String,
        val validationMessage: String? = null,
    ) : BlockingInteraction

    /**
     * @property sourceAbilityForgeId Forge SpellAbility id of the resolving stack ability that
     *   owns the optional effect. When set, the request names that ability and the prompt's
     *   first card parameter names its projected parent (falling back to [sourceId]).
     * @property promptNumber the count [customPromptId]'s text names, sent after the source card parameter.
     * @property promptCardId the other card [customPromptId]'s text names, sent after the source card parameter.
     */
    data class Optional(
        val sourceId: ForgeCardId?,
        val forceSnapshotBeforePrompt: Boolean,
        val customPromptId: Int?,
        val commanderReturn: CommanderReturnPromptContext?,
        val freeCast: FreeCast? = null,
        val etbPayLifeReplacement: Boolean = false,
        val sourceAbilityForgeId: Int? = null,
        val promptNumber: Int? = null,
        val promptCardId: ForgeCardId? = null,
        val mechanicTypes: List<CardMechanicType> = emptyList(),
    ) : BlockingInteraction

    /**
     * The opening-hand actions one player may take before the first turn (CR 103.6), offered in one request.
     * [Offer.takenByDefault] marks what an answer nobody chose takes: beginning the game with the card on the
     * battlefield, which the game did before it asked. Revealing a card is declined by default.
     */
    data class OpeningHandActions(
        val offers: List<Offer>,
    ) : BlockingInteraction {
        data class Offer(
            val sourceId: ForgeCardId,
            val takenByDefault: Boolean,
        )

        val defaultAnswer: OpeningHandAnswer
            get() = OpeningHandAnswer(offers.indices.filter { offers[it].takenByDefault }, final = true)
    }

    /** [sourceAbilityForgeId] is null when the resolving spell itself grants the cast: the spell is then the source. */
    data class FreeCast(
        val cardGrpId: Int,
        val abilityGrpId: Int,
        val sourceAbilityForgeId: Int?,
        val alternativeSourceForgeCardId: ForgeCardId,
    )

    /**
     * [instruction] says what the number is for, and the request then goes out as `ChooseAnyAmount`.
     * The card's X has no named-amount instruction and goes out as `ChooseX`.
     * [genericXReduction] is supplementary presentation for X, in units of generic mana.
     *
     * [sourceAbilityIds] are the Forge IDs the non-spell ability making the choice may be
     * projected under. The first one projected (on the stack, or reserved there) is the
     * request's `sourceId`; with none, the request names [sourceId], the card.
     */
    data class Numeric(
        val sourceId: ForgeCardId?,
        val min: Int,
        val max: Int,
        val defaultValue: Int,
        val instruction: String? = null,
        val sourceAbilityIds: List<Int> = emptyList(),
        val genericXReduction: Int? = null,
    ) : BlockingInteraction

    /**
     * @property canIgnoreBlockers the attacker may assign all of its damage as though it weren't
     *   blocked: the request carries a slot for the attacked player or [defenderCardId], and an
     *   answer that puts all of the damage there accepts.
     * @property defenderCardId the attacked permanent; null when the attacker attacks a player.
     * @property dividesAsChosen the damage is divided as the player chooses among [blockerIds] (here any
     *   creatures the defending player controls) and the defending player, with no lethal damage order.
     * @property defenderIsAsker the defending player of a [dividesAsChosen] division is the player asked.
     */
    @ConsistentCopyVisibility
    data class Damage private constructor(
        val attackerId: ForgeCardId,
        val blockerIds: List<ForgeCardId>,
        val damageDealt: Int,
        val hasDeathtouch: Boolean,
        val hasTrample: Boolean,
        val hasDefender: Boolean,
        val canIgnoreBlockers: Boolean,
        val defenderCardId: ForgeCardId?,
        val dividesAsChosen: Boolean,
        val defenderIsAsker: Boolean,
        val defenderSeatId: Int? = null,
    ) : BlockingInteraction {
        fun withDefenderSeat(seat: Int?) = copy(defenderSeatId = seat)

        companion object {
            fun of(
                attackerId: ForgeCardId,
                blockerIds: List<ForgeCardId>,
                damageDealt: Int,
                hasDeathtouch: Boolean,
                hasTrample: Boolean,
                hasDefender: Boolean,
                canIgnoreBlockers: Boolean = false,
                defenderCardId: ForgeCardId? = null,
                dividesAsChosen: Boolean = false,
                defenderIsAsker: Boolean = false,
            ): Damage =
                Damage(
                    attackerId,
                    blockerIds.toList(),
                    damageDealt,
                    hasDeathtouch,
                    hasTrample,
                    hasDefender,
                    canIgnoreBlockers,
                    defenderCardId,
                    dividesAsChosen,
                    defenderIsAsker,
                )
        }
    }
}

/**
 * The offers ([BlockingInteraction.OpeningHandActions.offers] indices) the player took. When not [final], the
 * player may take more of the rest and is asked again.
 */
data class OpeningHandAnswer(
    val taken: List<Int>,
    val final: Boolean,
)

/** Immutable declaration response values; the coordinator resolves engine actions. */
sealed interface DeclarationAnswer {
    /** Client-domain target identity. Forge resolves it from the published window. */
    sealed interface Target {
        data class Player(
            val seatId: Int,
        ) : Target

        data class Planeswalker(
            val instanceId: Int,
        ) : Target
    }

    @ConsistentCopyVisibility
    data class Attackers internal constructor(
        val attackerInstanceIds: List<Int>,
        val attackAlternativeByAttacker: Map<Int, Int>,
        val defenderByAttacker: Map<Int, Target>,
        val autoDeclare: Boolean,
        /** The recipient every auto-declared attacker attacks; null means the default defending player. */
        val autoDeclareTarget: Target?,
    ) : DeclarationAnswer {
        companion object {
            fun of(
                attackerInstanceIds: List<Int>,
                attackAlternativeByAttacker: Map<Int, Int> = emptyMap(),
                defenderByAttacker: Map<Int, Target> = emptyMap(),
                autoDeclare: Boolean = false,
                autoDeclareTarget: Target? = null,
            ): Attackers =
                Attackers(
                    attackerInstanceIds.toList(),
                    attackAlternativeByAttacker.toMap(),
                    defenderByAttacker.toMap(),
                    autoDeclare,
                    autoDeclareTarget,
                )
        }
    }

    @ConsistentCopyVisibility
    data class Blockers internal constructor(
        /** Per touched blocker, the attackers its response row names; empty removes its blocks. */
        val blockAssignments: Map<Int, List<Int>>,
        val touchedBlockerInstanceIds: List<Int>,
    ) : DeclarationAnswer {
        companion object {
            fun of(
                blockAssignments: Map<Int, List<Int>>,
                touchedBlockerInstanceIds: List<Int> = blockAssignments.keys.toList(),
            ): Blockers = Blockers(blockAssignments.mapValues { it.value.toList() }, touchedBlockerInstanceIds.toList())
        }
    }
}

/** Immutable client-domain damage response; the blocking runtime resolves card handles. */
data class DamageAssignmentCommand(
    val attackerInstanceId: Int,
    val assignments: List<DamageAssignmentRow>,
    val totalDamage: Int,
)

/** One raw client row. Duplicate rows remain visible until the runtime validates them. */
data class DamageAssignmentRow(
    val targetInstanceId: Int,
    val assignedDamage: Int,
)

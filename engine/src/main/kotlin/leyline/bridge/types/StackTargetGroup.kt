package leyline.bridge.types

/** One chosen target of a stack object's target group: a card, player seat or stack object, with its divided amount when allocated. */
data class StackTargetAffectee(
    val cardId: Int? = null,
    val seatId: Int? = null,
    val distribution: Int? = null,
    /** Forge SpellAbility.id of the targeted stack entry, including spell cards. */
    val stackAbilityId: Int? = null,
)

/** A chosen target group of one stack object, numbered from 1 in ability-chain order. */
data class StackTargetGroup(
    val index: Int,
    val affectees: List<StackTargetAffectee>,
    val promptId: Int,
    val abilityGrpId: Int,
)

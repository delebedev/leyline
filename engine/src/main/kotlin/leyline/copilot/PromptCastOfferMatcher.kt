package leyline.copilot

import forge.card.CardStateName
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbility
import leyline.bridge.types.AbilityLookup
import leyline.game.data.CardRepository
import leyline.game.data.lookupGrantedKeywordAbility
import leyline.game.mapping.ActionMapper
import leyline.game.mapping.CastDisplayCost
import leyline.game.mapping.CastRails
import leyline.game.mapping.GrantedAlternativeCosts
import leyline.game.mapping.ZoneCastRail
import leyline.game.mapping.bindsGrantedKeyword
import leyline.game.mapping.lookupAltGrpId
import leyline.game.snapshot.BoundCard
import leyline.game.state.AbilityIdentityLedger
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaRequirement

private val COPILOT_CAST_OFFERS =
    setOf(
        ActionType.Cast,
        ActionType.CastAdventure,
        ActionType.CastMdfc,
        ActionType.CastOmen,
        ActionType.CastLeftRoom,
        ActionType.CastRightRoom,
    )

/** Cast offers the copilot can submit through [leyline.match.ActionPerformer]. */
internal fun ActionType.isCopilotCastOffer(): Boolean = this in COPILOT_CAST_OFFERS

/**
 * The grant whose own `Cast` offer [sa] submits. A free copy of an Adventure, Omen or modal double-faced
 * back face has no such `Cast`: the face's own action carries it, so it matches like the face.
 */
private fun castOfferGrant(
    sa: SpellAbility,
    cards: CardRepository,
): StaticAbility? {
    val linkedFace = sa.isAdventure || sa.isOmen || (sa.hostCard?.isModal == true && sa.cardStateName == CardStateName.Backside)
    return GrantedAlternativeCosts
        .paymentGrant(
            sa,
            cards,
        )?.takeUnless { linkedFace && GrantedAlternativeCosts.resourceCostGrant(sa) == null }
}

internal fun choosePromptCastOfferForAbility(
    actions: List<Action>,
    sa: SpellAbility,
    player: Player,
    cardRepository: CardRepository,
    sourceInstanceId: Int,
    sourceGrpId: Int,
    ledger: AbilityIdentityLedger? = null,
): Action? {
    val variant = expectedCastVariant(sa, sourceGrpId, cardRepository, ledger)
    val eligible =
        when {
            castOfferGrant(sa, cardRepository) != null -> {
                val id = (variant as? ExpectedCastVariant.Alternative)?.alternativeGrpId ?: return null
                actions.filter { it.instanceId == sourceInstanceId && it.alternativeGrpId == id }
            }
            sa.isBasicSpell && variant == ExpectedCastVariant.Base -> actions.filter { it.alternativeGrpId == 0 }
            else -> {
                val host = sa.hostCard ?: return null
                val currentCard = player.game.findById(host.id) ?: host
                val grantRows = GrantedAlternativeCosts.paymentGrantOfferRows(currentCard, player, cardRepository)
                if (grantRows.isEmpty()) actions else actions.filterNot { it.alternativeGrpId in grantRows }
            }
        }
    return choosePromptCastOffer(
        actions = eligible,
        sourceInstanceId = sourceInstanceId,
        sourceGrpId = sourceGrpId,
        displayedManaCost = CastDisplayCost.requirements(sa, player, null),
        expectedAlternativeGrpId = (variant as? ExpectedCastVariant.Alternative)?.alternativeGrpId,
        preferBaseCast = variant == ExpectedCastVariant.Base && sa.cardStateName == CardStateName.Original,
    )
}

internal fun chooseCastVariant(
    sa: SpellAbility,
    sourceGrpId: Int,
    cardRepository: CardRepository,
    candidates: List<Action>,
    sourceInstanceId: Int,
    ledger: AbilityIdentityLedger? = null,
): Action? {
    val variant = expectedCastVariant(sa, sourceGrpId, cardRepository, ledger)
    val exact = chooseCastActionByVariant(candidates.filter { it.instanceId == sourceInstanceId }, variant)
    if (exact != null || castOfferGrant(sa, cardRepository) != null) return exact
    return chooseCastActionByVariant(candidates, variant)
}

/**
 * Selects the prompt's original cast action for a Forge-chosen spell ability.
 * Source identity is primary, displayed mana is the generic face/option
 * discriminator, and variant identity only resolves ties. Ambiguity fails
 * closed instead of defaulting to the first face.
 */
internal fun choosePromptCastOffer(
    actions: List<Action>,
    sourceInstanceId: Int,
    sourceGrpId: Int,
    displayedManaCost: List<ManaRequirement>,
    expectedAlternativeGrpId: Int? = null,
    preferBaseCast: Boolean = false,
): Action? {
    val castOffers = actions.filter { it.actionType.isCopilotCastOffer() }
    val instanceOffers = castOffers.filter { it.instanceId == sourceInstanceId }
    val sourceOffers =
        instanceOffers.ifEmpty {
            castOffers.filter { it.grpId != 0 && it.grpId == sourceGrpId }
        }
    if (sourceOffers.size == 1) return sourceOffers.single()
    if (sourceOffers.isEmpty()) return null

    val expectedMana = displayedManaCost.manaSignature()
    val matchingMana = sourceOffers.filter { it.manaCostList.manaSignature() == expectedMana }
    val narrowed = matchingMana.ifEmpty { sourceOffers }
    if (narrowed.size == 1) return narrowed.single()

    if (expectedAlternativeGrpId != null) {
        narrowed.singleOrNull { it.alternativeGrpId == expectedAlternativeGrpId }?.let { return it }
    }
    if (preferBaseCast) {
        narrowed.singleOrNull { it.actionType == ActionType.Cast && it.alternativeGrpId == 0 }?.let { return it }
    }
    return null
}

internal fun List<ManaRequirement>.manaSignature(): List<String> =
    map { requirement ->
        "${requirement.colorList.map { it.number }.sorted().joinToString(",")}:${requirement.count}"
    }.sorted()

private fun expectedCastVariant(
    sa: SpellAbility,
    grpId: Int,
    cardRepository: CardRepository,
    ledger: AbilityIdentityLedger?,
): ExpectedCastVariant {
    if (!sa.isSpell) return ExpectedCastVariant.Base
    castOfferGrant(sa, cardRepository)?.let { grant ->
        return GrantedAlternativeCosts.grantAbilityGrpId(grant, cardRepository)?.let(ExpectedCastVariant::Alternative)
            ?: ExpectedCastVariant.UnresolvedAlternative
    }
    val rails = CastRails.all.filter { it.saPredicate(sa) }
    if (rails.isEmpty()) return ExpectedCastVariant.Base
    val altCosts = BoundCard.bindAltCosts(cardRepository.findByGrpId(grpId), cardRepository)
    val lookupPairs = ActionMapper.altCostLookupPairs(sa)

    fun <T> AbilityLookup<T>.counted() = also { ledger?.record(AbilityIdentityLedger.Site.CopilotCast, it) }
    val alternativeGrpId =
        rails.firstNotNullOfOrNull { rail ->
            (rail as? ZoneCastRail)
                ?.takeIf { it.bindsGrantedKeyword }
                ?.let {
                    CastRails.lookupGrantableKeywordRow(
                        it.kind.keywordBaseId,
                        grantedLookup = { cardRepository.lookupGrantedKeywordAbility(sa) },
                        ownRow = { altCosts.firstOrNull { row -> row.keywordBaseId == it.kind.keywordBaseId }?.abilityGrpId },
                    )
                }?.counted()
                ?.valueOrNull()
        } ?: cardRepository.lookupGrantedKeywordAbility(sa)?.counted()?.valueOrNull()
            ?: rails.firstNotNullOfOrNull { rail ->
                lookupAltGrpId(rail, altCosts, lookupPairs).counted().valueOrNull()?.takeIf { it > 0 }
            }
    return alternativeGrpId?.let(ExpectedCastVariant::Alternative) ?: ExpectedCastVariant.UnresolvedAlternative
}

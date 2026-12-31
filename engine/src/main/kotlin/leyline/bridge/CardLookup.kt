package leyline.bridge

import forge.card.CardStateName
import forge.game.Game
import forge.game.GameActionUtil
import forge.game.GameEntity
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardCopyService
import forge.game.card.CardPlayOption
import forge.game.combat.CombatUtil
import forge.game.keyword.Keyword
import forge.game.player.Player
import forge.game.spellability.LandAbility
import forge.game.spellability.OptionalCost
import forge.game.spellability.Spell
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbilityCantBeCast
import forge.game.zone.ZoneType
import leyline.FaultContainment
import leyline.bridge.handoff.Target
import leyline.bridge.types.ForgeCardId

internal val searchableZones =
    listOf(
        ZoneType.Hand,
        ZoneType.Battlefield,
        ZoneType.Graveyard,
        ZoneType.Exile,
        ZoneType.Library,
        ZoneType.Command,
        ZoneType.Stack,
    )

fun findCard(
    game: Game,
    cardId: ForgeCardId,
): Card? = game.getCardsIn(searchableZones).firstOrNull { it.id == cardId.value }

internal fun resolveTarget(
    game: Game,
    target: Target,
): forge.game.GameObject? =
    when (target) {
        is Target.Card -> findCard(game, target.cardId)
        is Target.Player -> game.getPlayer(target.playerId.value)
    }

internal fun resolveAttackDefender(
    game: Game,
    attackingPlayer: Player,
    defender: Target?,
): GameEntity? =
    when (defender) {
        is Target.Card -> {
            val card = findCard(game, defender.cardId)
            card?.takeIf { it in CombatUtil.getAllPossibleDefenders(attackingPlayer) }
        }
        is Target.Player -> {
            val playerDefender = game.getPlayer(defender.playerId.value)
            if (playerDefender != null && playerDefender.isOpponentOf(attackingPlayer)) playerDefender else null
        }
        null -> attackingPlayer.opponents.singleOrNull()
    }

/**
 * All castable spell abilities for a card, including alternative costs
 * (Overload, Flashback, Escape, etc.). Stable ordering: base ability first,
 * then alt costs in engine order.
 *
 * [checkTiming] false skips the final cast timing filter for embedded action
 * lists built while another player holds the turn. Room unlocks always come
 * from Forge's available actions.
 *
 * A card whose listing throws has none in a running match ([FaultContainment]).
 */
fun getAllCastableAbilities(
    card: Card,
    player: Player,
    checkTiming: Boolean = true,
): List<SpellAbility> = collectCastableAbilities(card, player, checkTiming).allowed

/** Matched at cast start, not an executable cast or a permission to start payment. */
internal data class ProhibitedCast(
    val spell: SpellAbility,
    val source: Card,
)

internal data class CastCandidates(
    val allowed: List<SpellAbility>,
    val prohibited: List<ProhibitedCast> = emptyList(),
)

internal fun collectCastableAbilities(
    card: Card,
    player: Player,
    checkTiming: Boolean = true,
    collectProhibitions: Boolean = false,
): CastCandidates =
    FaultContainment.contain("castable abilities", { listedName(card) }, { CastCandidates(emptyList()) }) {
        castableAbilities(card, player, checkTiming, collectProhibitions)
    }

/** The card's printed name, also while it is face down or an empty Room, whose current name is "". */
private fun listedName(card: Card): String = card.getState(CardStateName.Original)?.name?.takeIf { it.isNotEmpty() } ?: card.name

private fun castableAbilities(
    card: Card,
    player: Player,
    checkTiming: Boolean,
    collectProhibitions: Boolean,
): CastCandidates {
    // Face-down exile has no current spells; original abilities retain Forge's
    // player-specific cast permissions and alternative costs without revealing the card.
    val baseAbilities =
        if (card.isFaceDown && card.isInZone(ZoneType.Exile) && card.getSpells().isEmpty()) {
            card.getOriginalState(forge.card.CardStateName.Original)?.nonManaAbilities?.filter { it.isSpell }
                ?: emptyList()
        } else {
            card.getSpells() + secondaryFaceSpellAbilities(card)
        }

    // No early-return for empty baseAbilities: the keyword-handSA appendage
    // (Plot/Foretell/Suspend) and the Room unlock-SA appendage below add zone-specific
    // SAs that aren't in `card.getSpells()`. Bailing here would drop those
    // entire categories.
    val expanded = mutableListOf<SpellAbility>()
    val withAddCosts = mutableListOf<SpellAbility>()
    for (sa in baseAbilities) {
        sa.setActivatingPlayer(player)
        if (sa.isSpell && hasAdditionalCostChoice(card)) {
            expanded.addAll(additionalCostOptions(sa, player))
        } else {
            withAddCosts.addAll(GameActionUtil.getAdditionalCostSpell(sa))
        }
    }
    for (sa in withAddCosts) {
        sa.setActivatingPlayer(player)
        expanded.addAll(withAlternativeCosts(sa, player))

        for (optional in GameActionUtil.getOptionalCostValues(sa)) {
            if (optional.type != OptionalCost.Jumpstart && optional.type != OptionalCost.Retrace) continue
            val optionalSa = GameActionUtil.addOptionalCosts(sa, listOf(optional))
            optionalSa.setActivatingPlayer(player)
            expanded.add(optionalSa)
        }
    }

    // Plot, Foretell and Suspend's hand SAs are added by Forge as KeywordInstance abilities
    // (CardFactoryUtil K:Plot: / K:Foretell: / K:Suspend:) and aren't returned by card.getSpells()
    // — append directly from card.spellAbilities so they're reachable through the
    // same index space the cast pathway uses (action emit, alt-cost resolution,
    // SpellExecutor.castSpell).
    //
    // Disguise's hand SA is similarly KeywordInstance-attached: Forge's
    // `abilityCastFaceDown(card, intrinsic, "Disguise")` builds a face-down
    // Spell with `setCastFaceDown(true)`. The face-up turn-face-up SA uses the
    // activation path below, not the castable-spell index space.
    //
    // Dedup by SA reference: `card.getSpells()` may already return the
    // disguise face-down SA on some printings (KeywordInstance.addSpellAbility
    // can propagate into the host card's intrinsic SA list), in which case
    // the SA appears once via `baseAbilities` and once via the keyword scan.
    // Without the `!in expanded` filter the cast offer surfaces twice.
    appendKeywordHandSAs(card, player, expanded)
    appendMdfcBackFaceSAs(card, player, expanded)

    // The battlefield unlocks share the cast index space with the door spells from hand.
    // Forge's full enumeration owns unlock timing because the unlock SA itself does not.
    if (card.isRoom && card.isInPlay) {
        expanded.addAll(card.getAllPossibleAbilities(player, true).filter(SpellAbility::isUnlock).sortedBy { it.cardStateName })
    }

    if (!checkTiming) return CastCandidates(expanded)
    val prohibited = if (collectProhibitions) mutableListOf<ProhibitedCast>() else null
    val onProhibitedCast: ((ProhibitedCast) -> Unit)? = prohibited?.let { list -> { list.add(it) } }
    // Timing is judged on the face being cast, as Forge's own cast check does: the instant
    // Adventure, omen, back face or split half of a card shown as a creature has instant timing.
    val allowed =
        expanded.filter {
            it.canPlay() &&
                it.canCastTiming(it.getAlternateHost(it.hostCard) ?: it.hostCard, player) &&
                passesCastStartChecks(it, onProhibitedCast)
        }
    return CastCandidates(allowed, prohibited.orEmpty())
}

/** A card whose additional cost is a choice of options, such as "discard a card or pay {2}". */
internal fun hasAdditionalCostChoice(card: Card): Boolean = card.keywords.any { it.original.startsWith("AlternateAdditionalCost") }

/**
 * [sa] followed by its alternative costs and cast permissions; one strictly cheaper in mana alone,
 * with no spending restriction, comes first.
 */
private fun withAlternativeCosts(
    sa: SpellAbility,
    player: Player,
): List<SpellAbility> {
    // A strictly cheaper mana-only alternative stands in for the printed cost, unless it restricts the
    // mana that may pay it: Security Rhox's {R}{G} needs Treasure mana, so its printed cost stays first.
    val (priority, other) =
        GameActionUtil.getAlternativeCosts(sa, player, false).partition { altSa ->
            !altSa.hasParam("ManaRestriction") &&
                sa.payCosts != null &&
                sa.payCosts.isOnlyManaCost &&
                altSa.payCosts != null &&
                altSa.payCosts.isOnlyManaCost &&
                sa.payCosts.totalMana.compareTo(altSa.payCosts.totalMana) == 1
        }
    return priority + sa + other
}

/**
 * One ability per additional-cost option of each way to cast [sa]. Forge applies the
 * option to the ability being cast, after its alternative cost or cast permission,
 * and keeps an option only where that ability is castable. Options are therefore
 * built on each alternative cost and permission: a commander in the command zone
 * is castable only through its permission, so options built on its printed
 * ability alone would all be dropped.
 */
private fun additionalCostOptions(
    sa: SpellAbility,
    player: Player,
): List<SpellAbility> =
    withAlternativeCosts(sa, player).flatMap { cast ->
        cast.setActivatingPlayer(player)
        val options = GameActionUtil.getAdditionalCostSpell(cast)
        options.forEach { it.setActivatingPlayer(player) }
        if (cast !== sa) return@flatMap options
        options +
            options.flatMap { option ->
                GameActionUtil
                    .getOptionalCostValues(option)
                    .filter { it.type == OptionalCost.Jumpstart || it.type == OptionalCost.Retrace }
                    .map { optional -> GameActionUtil.addOptionalCosts(option, listOf(optional)).also { it.setActivatingPlayer(player) } }
            }
    }

/**
 * Checks Forge makes only once a cast has started, so its castable lists skip them: a cast
 * permission valid only for some stack state (`ValidAfterStack`, such as a mana value condition)
 * and "can't be cast" restrictions, from the spell itself or any other permanent. A cast failing
 * either would be offered and then refused. Both read the spell as it would be on the stack.
 * An X spell's mana value there depends on the X still to be chosen: its permission is left to
 * Forge's own check after X is announced, and it passes the restrictions when any X up to
 * [MAX_CHECKED_X] does.
 */
internal fun passesCastStartChecks(
    ability: SpellAbility,
    onProhibitedCast: ((ProhibitedCast) -> Unit)? = null,
): Boolean {
    val permission = ability.hasParam("ValidAfterStack")
    if (!ability.isSpell && !permission) return true
    val xCount = ability.hostCard.manaCost.countX()
    val hasX = xCount > 0 || ability.costHasManaX()
    val host = stackCopyOfHost(ability)
    if (permission && !hasX && !ability.copy(host, true).isLegalAfterStack) return false
    if (!ability.isSpell) return true
    if (!hasX) {
        if (onProhibitedCast != null && ability is Spell && ability.isOrdinaryFixedCast()) {
            val prohibition = StaticAbilityCantBeCast.getCastProhibition(ability, host, ability.activatingPlayer)
            if (prohibition != null) onProhibitedCast(ProhibitedCast(ability, prohibition.hostCard))
            return prohibition == null
        }
        return ability.checkRestrictions(host, ability.activatingPlayer)
    }
    val xFreeManaValue = host.cmc
    return (0..MAX_CHECKED_X).any { x ->
        host.setLKICMC(xFreeManaValue + x * xCount.coerceAtLeast(1))
        ability.checkRestrictions(host, ability.activatingPlayer)
    }
}

private fun Spell.isOrdinaryFixedCast(): Boolean {
    if (!isBasicSpell || cardStateName != CardStateName.Original || mayPlay != null || keyword != null) return false
    return !hasParam("WithoutManaCost") && payCosts?.hasXInAnyCostPart() != true
}

/**
 * The largest X an X spell's restrictions are checked at. Mana value restrictions can combine to
 * leave only a window of X legal (Brisela with Lavinia), so every X up to it is checked.
 */
private const val MAX_CHECKED_X = 20

/**
 * The spell's host as it would be on the stack, as Forge's AI builds it before checking a cast:
 * the face being cast, its mana value recomputed there, and the zone it is cast from.
 */
private fun stackCopyOfHost(ability: SpellAbility): Card {
    val card = ability.hostCard
    val host = CardCopyService.getLKICopy(ability.getAlternateHost(card) ?: card)
    host.setLKICMC(-1)
    host.setLastKnownZone(card.game.stackZone)
    host.setCastFrom(card.zone)
    return host
}

/** Check this announced X on the cast face, letting Forge read its stack mana value. */
internal fun passesAnnouncedCastChecks(ability: SpellAbility): Boolean {
    val host = stackCopyOfHost(ability)
    val cast = ability.copy(host, true)
    host.castSA = cast
    return cast.checkRestrictions(host, cast.activatingPlayer) && cast.isLegalAfterStack
}

private fun secondaryFaceSpellAbilities(card: Card): List<SpellAbility> {
    if (card.isInPlay ||
        !card.hasState(forge.card.CardStateName.Secondary) ||
        card.currentStateName != forge.card.CardStateName.Original
    ) {
        return emptyList()
    }
    return card
        .getState(forge.card.CardStateName.Secondary)
        .nonManaAbilities
        .filter { it.isSpell && !(it.isAdventure && card.isOnAdventure) }
}

/** Suspend's special action from hand: the keyword's non-spell ability, not the spell it later casts. */
internal fun isSuspendHandAction(sa: SpellAbility): Boolean = !sa.isSpell && !sa.isTrigger && sa.isKeyword(Keyword.SUSPEND)

private fun appendKeywordHandSAs(
    card: Card,
    player: Player,
    expanded: MutableList<SpellAbility>,
) {
    val keywordHandSAs =
        card.spellAbilities.filter {
            (it.isPlotting || it.isForetelling || isSuspendHandAction(it) || it.isCastFaceDown) &&
                expanded.none { existing -> existing === it }
        }
    keywordHandSAs.forEach { it.setActivatingPlayer(player) }
    expanded.addAll(keywordHandSAs)
}

private fun appendMdfcBackFaceSAs(
    card: Card,
    player: Player,
    expanded: MutableList<SpellAbility>,
) {
    if (!card.isModal || !card.hasState(forge.card.CardStateName.Backside)) return
    val fromHand = card.isInZone(ZoneType.Hand)
    for (sa in card.getState(forge.card.CardStateName.Backside).spellAbilities) {
        if (sa.isSpell && expanded.none { existing -> existing === sa }) {
            sa.setActivatingPlayer(player)
            expanded.add(sa)
            // Keep zone permissions outside the hand; in hand, enumerate
            // the alternate prices that the dedicated face offer can show.
            GameActionUtil.getAlternativeCosts(sa, player, fromHand).forEach {
                if (!fromHand || it.isGrantedFreeCast() || it.payCosts?.isOnlyManaCost == true) {
                    it.setActivatingPlayer(player)
                    expanded.add(it)
                }
            }
        }
    }
}

/** Forge waived the printed mana cost or set an alternative price of {0}. */
internal fun SpellAbility.isGrantedFreeCast(): Boolean {
    if (!isSpell || isBasicSpell) return false
    val grant = mayPlayOption
    if (grant?.payManaCost == CardPlayOption.PayManaCost.NO && grant.host != hostCard) return true
    val price = grant?.altManaCost ?: payCosts ?: return false
    return price.isOnlyManaCost && price.totalMana.isZero
}

fun buildMdfcBackLandAbility(card: Card): LandAbility? {
    if (!card.isModal || !card.hasState(forge.card.CardStateName.Backside)) return null
    val backState = card.getState(forge.card.CardStateName.Backside)
    if (!backState.type.isLand) return null
    return LandAbility(card, backState)
}

/**
 * Whether [card] is a land for a land play. A face-down card (one exiled face
 * down with a play permission) is judged by its own characteristics, which its
 * face-down state hides.
 */
fun isPlayableAsLand(card: Card): Boolean = card.isLand || card.isFaceDown && card.getState(CardStateName.Original).type.isLand

fun getPlayableLandAbility(
    card: Card,
    player: Player,
): LandAbility? = card.getAllPossibleAbilities(player, true).firstOrNull { it.isLandAbility } as? LandAbility

fun chooseCastAbility(
    card: Card,
    player: Player,
    checkTiming: Boolean = true,
): SpellAbility? {
    val all = getAllCastableAbilities(card, player, checkTiming)
    if (all.isEmpty()) return null
    return all.firstOrNull { it.hasParam("WithoutManaCost") } ?: all.first()
}

/** A card whose listing throws has none in a running match ([FaultContainment]). */
fun getNonManaActivatedAbilities(
    card: Card,
    player: Player,
): List<SpellAbility> = getNonManaActivatedAbilities(card, player, preProbeAbilities = null)

/** [preProbeAbilities] must come from this card in the current call, before any ability probe. */
internal fun getNonManaActivatedAbilities(
    card: Card,
    player: Player,
    preProbeAbilities: Collection<SpellAbility>?,
): List<SpellAbility> =
    FaultContainment.contain("activated abilities", { listedName(card) }, { emptyList() }) {
        nonManaActivatedAbilities(card, player, preProbeAbilities)
    }

private fun nonManaActivatedAbilities(
    card: Card,
    player: Player,
    preProbeAbilities: Collection<SpellAbility>?,
): List<SpellAbility> {
    val abilities = mutableListOf<SpellAbility>()
    val sourceAbilities =
        if (card.isInPlay && card.controller != player) {
            card.spellAbilities.filter(SpellAbility::hasNonControllerActivator)
        } else {
            activationSources(card, player, preProbeAbilities)
        }
    for (ability in sourceAbilities) {
        ability.setActivatingPlayer(player)
        val isSpecialTurnFaceUp =
            ability.isTurnFaceUp && card.isFaceDown && card.isInZone(ZoneType.Battlefield)
        if (!ability.isActivatedAbility && !isSpecialTurnFaceUp && !CompanionAction.matches(ability)) continue
        if (ability.isManaAbility()) continue
        if (isReconfigureUnattach(ability) && !card.isAttachedToEntity) continue
        abilities.add(ability)
        abilities.addAll(GameActionUtil.getAlternativeCosts(ability, player, false))
    }
    return abilities
}

private fun activationSources(
    card: Card,
    player: Player,
    preProbeAbilities: Collection<SpellAbility>?,
): List<SpellAbility> {
    val sources = card.spellAbilities.toMutableList()
    val sourceIds = sources.map { it.id }.toMutableSet()
    for (ability in (preProbeAbilities ?: card.allSpellAbilities.orEmpty())) {
        if ((isReconfigureUnattach(ability) || CompanionAction.matches(ability)) && sourceIds.add(ability.id)) {
            sources.add(ability)
        }
    }
    // Only ask Forge for the turn-face-up rail of a permanent in play.
    if (card.isFaceDown && card.isInPlay) {
        for (ability in card.getAllPossibleAbilities(player, false)) {
            if (ability.isTurnFaceUp && sourceIds.add(ability.id)) sources.add(ability)
        }
    }
    return sources
}

/** Forge defaults to the source's controller ("You"). Anything else needs Forge's legality check. */
internal fun SpellAbility.hasNonControllerActivator(): Boolean = isActivatedAbility && restrictions.activator != "You"

private fun isReconfigureUnattach(ability: SpellAbility): Boolean =
    ability.api == ApiType.Unattach && ability.getParam("PrecostDesc") == "Reconfigure"

/**
 * Forge's answer to whether this may be activated now. `canPlay()` does not apply `CantBeActivated`
 * statics (Linvala, Pithing Needle); `checkRestrictions` does. The second check walks every static
 * ability, so it runs only for activated abilities `canPlay()` already passes.
 */
internal fun SpellAbility.canActivate(): Boolean =
    canPlay() && (!isActivatedAbility || checkRestrictions(activatingPlayer ?: hostCard.controller))

/** Forge reads the cards paid as `Sacrificed` only after it has paid the cost. */
internal fun SpellAbility.reflectsSacrificedMana(): Boolean =
    api == ApiType.ManaReflected && getParam("Valid") == "Defined.Sacrificed" && getParam("ReflectProperty") == "Produce"

fun getPlayableManaAbilities(
    card: Card,
    player: Player,
): List<SpellAbility> {
    val abilities = mutableListOf<SpellAbility>()
    for (ability in card.manaAbilities) {
        if (card.isInPlay && card.controller != player && !ability.hasNonControllerActivator()) continue
        ability.setActivatingPlayer(player)
        if (ability.canActivate()) abilities.add(ability)
    }
    return abilities
}

/** Hand is always castable; other zones allowed if the card has mayPlay grants for the given player. */
internal fun canCastFromZone(
    card: Card,
    zone: ZoneType?,
    player: Player = card.controller,
): Boolean {
    if (zone == null) return false
    if (zone == ZoneType.Hand) return true
    return card.mayPlay(player).isNotEmpty()
}

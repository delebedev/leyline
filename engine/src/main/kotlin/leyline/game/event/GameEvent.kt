package leyline.game.event

import forge.card.CardStateName
import forge.game.zone.ZoneType
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.ResolvedAbilityIdentity
import leyline.bridge.types.RevealZone
import leyline.bridge.types.SeatId
import leyline.bridge.types.SelectedAdditionalCost

/**
 * Lightweight zone enum for [GameEvent]. Decoupled from forge.game.zone.ZoneType
 * so the event/annotation layer has zero forge dependencies. Mapping from
 * forge ZoneType happens in [GameEventCollector] at the bridge boundary.
 */
enum class Zone {
    Hand,
    Library,
    Graveyard,
    Battlefield,
    Exile,
    Stack,
    Command,
    Sideboard,
    Other,
    ;

    companion object {
        /** Map from forge ZoneType name. Called only in GameEventCollector. */
        fun fromForge(forgeZone: ZoneType): Zone =
            when (forgeZone) {
                ZoneType.Hand -> Hand
                ZoneType.Library -> Library
                ZoneType.Graveyard -> Graveyard
                ZoneType.Battlefield -> Battlefield
                ZoneType.Exile -> Exile
                ZoneType.Stack -> Stack
                ZoneType.Command -> Command
                ZoneType.Sideboard -> Sideboard
                ZoneType.Flashback,
                ZoneType.Ante,
                ZoneType.Merged,
                ZoneType.SchemeDeck,
                ZoneType.PlanarDeck,
                ZoneType.AttractionDeck,
                ZoneType.Junkyard,
                ZoneType.ContraptionDeck,
                ZoneType.StickerSheets,
                ZoneType.Subgame,
                ZoneType.ExtraHand,
                ZoneType.None,
                -> Other
            }
    }
}

/**
 * Protocol-oriented game events captured from the Forge engine's EventBus.
 *
 * These replace state-diff inference inside [leyline.game.mapping.StateProjectionCompiler]:
 * instead of comparing zone snapshots and guessing what happened, the
 * [GameEventCollector] captures rich events as they fire and the annotation
 * builder converts them directly into client protocol annotations.
 *
 * All IDs here are **Forge card IDs** (not client instanceIds). The bridge
 * resolves them to instanceIds at annotation-build time so the event layer
 * stays decoupled from protocol ID allocation.
 *
 * **Forge extension pattern:** When Forge's built-in events lack per-card
 * granularity (e.g. GameEventSurveil carries counts but no card IDs), we add
 * per-card events to our fork (e.g. GameEventCardSurveiled) and fire them from
 * the engine. This keeps the collector simple — one visit method per event type —
 * instead of correlating summary events with zone changes after the fact.
 * Consider extending Forge when a new mechanic needs per-card category resolution.
 */

/** Why a permanent was destroyed — selects the wire transfer category. */
enum class DestructionCause { Effect, LethalDamage, Deathtouch }

/** Rules source that selects the DamageDealt presentation type. */
enum class DamageSourceKind { Combat, SpellOrAbility, Fight }

/** An attachment points either to a Forge card or to a match seat. */
sealed interface AttachmentTarget {
    data class Permanent(
        val cardId: ForgeCardId,
    ) : AttachmentTarget

    data class Player(
        val seatId: SeatId,
    ) : AttachmentTarget

    fun affectedId(resolveCard: (ForgeCardId) -> InstanceId): Int =
        when (this) {
            is Permanent -> resolveCard(cardId).value
            is Player -> seatId.value
        }
}

sealed interface GameEvent {
    data class CompanionToHand(
        val cardId: ForgeCardId,
        val seatId: SeatId,
        val originalInstanceId: Int,
        val manaPayments: List<ManaPayment>,
    ) : GameEvent

    data class OpeningHandAction(
        val cardId: ForgeCardId,
        val seatId: SeatId,
        val abilityForgeId: Int,
        val abilityGrpId: Int,
    ) : GameEvent

    /** A land was played from hand to battlefield.
     *  [colorOrdinals] = client ManaColor proto ordinals (W=1, U=2, B=3, R=4, G=5).
     *  Single-ability lands produce one entry; dual/multi-lands produce multiple. */
    data class LandPlayed(
        val cardId: ForgeCardId,
        val seatId: SeatId,
        val colorOrdinals: List<Int> = emptyList(),
        val isMdfc: Boolean = false,
    ) : GameEvent

    /**
     * One mana globe spent to pay for a spell. [color] is Forge's colour byte for the mana, not a
     * `ManaColor`; converge reads it as a mask, and `ManaPaid` maps it through `WubrgColorMapping`.
     * [tapsSource] is true when the producing activation paid a {T} cost. [fromPool] is true
     * for a unit whose activation was already reported or that came from a resolving effect with
     * no activation bracket. The payment then adds only its `ManaPaid`.
     */
    data class ManaPayment(
        val sourceCardId: ForgeCardId,
        val color: Int,
        val abilityGrpId: Int = 0,
        val tapsSource: Boolean = true,
        val fromPool: Boolean = false,
        /** A prior activation's published source identity for a residual mana unit. */
        val sourceInstanceId: InstanceId? = null,
        /** Whose mana pool paid, when known; with assist not always the caster's. */
        val payingSeat: SeatId? = null,
    )

    /** A spell or ability was cast (hand/battlefield → stack).
     *
     * [altCostAbilityGrpId] — when non-zero, the spell was cast for an alternate
     * cost (Madness, Flashback, Warp, Cycling, Impending). Carries the client
     * ability grpId for that alt-cost. Used to emit the persistent
     * `CastingTimeOption CastThroughAbility` annotation and the `alternativeGrpId` detail
     * key on UserActionTaken. Zero means a regular hardcast.
     */
    data class SpellCast(
        val cardId: ForgeCardId,
        val seatId: SeatId,
        /** Card-definition identity of the spell face while it is on the stack. */
        val spellGrpId: Int = 0,
        val manaPayments: List<ManaPayment> = emptyList(),
        /** Graveyard identities consumed by delve before their exile identities are projected. */
        val delvePaymentInstanceIds: List<InstanceId> = emptyList(),
        /** Distinct W/U/B/R/G ordinals retained from a Converge cast payment. */
        val colorsSpentToCast: List<Int> = emptyList(),
        /** True for every Opus trigger, including the below-five base branch. */
        val opusTrigger: Boolean = false,
        /** Five-plus Opus trigger state retained when the stack item collapses between snapshots. */
        val opusActive: Boolean = false,
        /** Void trigger state retained for its player-to-source-and-ability marker lifecycle. */
        val voidTrigger: Boolean = false,
        val isAdventure: Boolean = false,
        val isOmen: Boolean = false,
        val isMdfc: Boolean = false,
        val altCostAbilityGrpId: Int = 0,
        /** Cast-through ability identity when it differs from [altCostAbilityGrpId]. */
        val castAbilityGrpId: Int = altCostAbilityGrpId,
        val isFlashback: Boolean = false,
        /** Shared action identity when an activation has a distinct stack definition. */
        val activationActionGrpId: Int = 0,
        /** Explicit stack iid for collapsed copy-cast flows that may resolve before the next snapshot. */
        val stackInstanceId: Int = 0,
        /** Published source at activation or the holder of an inherent trigger. */
        val sourceInstanceIdAtCast: InstanceId? = null,
        /**
         * True when the stack item is an Ability gameObject (triggered OR
         * activated), not a player-cast spell. The SpellCast-driven
         * cast-action UAT and per-source mana bracket emission gates on
         * `!isAbility` so activated abilities don't pick up a `Cast` UAT
         * against the source card's battlefield iid.
         */
        val isAbility: Boolean = false,
        /** True if this is a triggered ability landing on the stack, not a player-cast spell. */
        val isTrigger: Boolean = false,
        /** Forge SpellAbility id when [isTrigger] or [isAbility] — used to mint the stack-ability instanceId. */
        val abilityForgeId: Int = 0,
        /** Client ability grpId for ability lifecycle annotations, when known. */
        val abilityGrpId: Int = 0,
        val abilityIdentity: ResolvedAbilityIdentity? = null,
        /** True for an activated Discover stack item, which carries a type-2 LinkInfo source relation. */
        val isActivatedDiscover: Boolean = false,
        /** Original Paradigm spell behind a delayed-trigger helper, observed when the trigger fires. */
        val paradigmSourceCardId: ForgeCardId? = null,
        /**
         * Exact object that caused the trigger. Spell-cast and zone-change triggers
         * point at that card's frame-local iid. A death in the same frame points at the
         * old battlefield instance instead, chosen by `TriggeringObjectProjection.deathInFrame`.
         * Enlist points at the creature tapped to pay the cost. Falls back to the source only when Forge supplies no object.
         */
        val triggeringObjectCardId: ForgeCardId? = null,
        val triggeringObjectInstanceId: InstanceId? = null,
        /** Forge supplied both the battlefield object and its new incarnation for this trigger. */
        val triggeringBattlefieldMove: Boolean = false,
        val returnsSelfOnDeath: Boolean = false,
        /** Forge SpellAbility.id of the spell or ability that triggered ward. */
        val wardTargetingAbilityId: Int? = null,
        /**
         * Source zone (ZoneIds) the ability was activated from. Populated for
         * activated abilities ([isAbility] && ![isTrigger]) so the
         * `AbilityInstanceCreated` annotation carries the right `source_zone`
         * detail (31=Hand for cycling/channel, 33=Graveyard for unearth/embalm).
         * Zero when not applicable. Paradigm and player speed triggers use it
         * for the published source zone of their stack spell or trigger holder.
         */
        val activationZoneId: Int = 0,
        /** Non-zero when the cast paid Kicker. The per-card kicker ability grpId
         *  (looked up via cardRepository.findKeywordAbilityGrpId on KICKER base).
         *  Drives the persistent CastingTimeOption type=Kicker annotation. */
        val kickerAbilityGrpId: Int = 0,
        /** Non-zero when the cast paid a Waterbend additional cost. */
        val additionalCostGrpId: Int = 0,
        /** Selected additional-cost meaning, independent of protocol label identity. */
        val selectedCost: SelectedAdditionalCost? = null,
        /** Non-zero when the cast chose an X value. Drives the persistent
         *  CastingTimeOption type=ChooseX_a7b4 annotation with this value. */
        val chosenX: Int = 0,
        /** Root Forge SpellAbility id for joining child operations to this stack item. */
        val rootAbilityForgeId: Int = 0,
        /** Wrapped/effected Forge ability id for exact operation-to-stack joins. */
        val stackAbilityForgeId: Int = 0,
    ) : GameEvent

    /** A spell or ability finished resolving (stack → battlefield/graveyard/exile). */
    data class SpellResolved(
        val cardId: ForgeCardId,
        val hasFizzled: Boolean,
        /** Card-definition identity of the resolving spell face. */
        val spellGrpId: Int = 0,
        /** True if the resolved item was a triggered ability rather than a cast spell. */
        val isTrigger: Boolean = false,
        /**
         * True if the resolved item was a player-activated ability
         * (cycling/channel/unearth/embalm/etc.). Distinct from [isTrigger];
         * both go through the AbilityInstance lifecycle but only triggers
         * carry a TriggeringObject persistent annotation.
         */
        val isAbility: Boolean = false,
        /** Forge SpellAbility id when [isTrigger] or [isAbility] — used to mint the stack-ability instanceId. */
        val abilityForgeId: Int = 0,
        /** Client ability grpId for ability lifecycle annotations, when known. */
        val abilityGrpId: Int = 0,
        val abilityIdentity: ResolvedAbilityIdentity? = null,
        /** Original Paradigm spell behind a delayed-trigger helper, retained from its cast event. */
        val paradigmSourceCardId: ForgeCardId? = null,
        /** True when the resolved spell is a Paradigm copy cast from exile. */
        val isParadigmCopy: Boolean = false,
        /** Stack iid allocated when the Paradigm copy was cast. */
        val stackInstanceId: Int = 0,
        /** Root Forge SpellAbility id for joining child operations to this stack item. */
        val rootAbilityForgeId: Int = 0,
        /** Wrapped/effected Forge ability id for exact operation-to-stack joins. */
        val stackAbilityForgeId: Int = 0,
        /** Published source at activation, retained even if its permanent left before resolution. */
        val sourceInstanceIdAtCast: InstanceId? = null,
    ) : GameEvent

    /** A card changed zones (generic — covers destroy, exile, sacrifice, bounce, etc.). */
    data class ZoneChanged(
        val cardId: ForgeCardId,
        val from: Zone,
        val to: Zone,
    ) : GameEvent

    /** A permanent changed phasing status without changing zones. */
    data class CardPhased(
        val cardId: ForgeCardId,
        val phasedOut: Boolean,
        val affectorAbilityForgeId: Int = 0,
        val affectorSpellCardId: ForgeCardId? = null,
    ) : GameEvent

    /** A permanent was tapped or untapped. */
    data class CardTapped(
        val cardId: ForgeCardId,
        val tapped: Boolean,
        val affectorCardId: ForgeCardId? = null,
        val affectorAbilityForgeId: Int = 0,
        val affectorSpellCardId: ForgeCardId? = null,
        /** The ability whose cost this tap paid, when it was paid as an activation cost. */
        val paidFor: CostPayer? = null,
    ) : GameEvent

    /** Damage was dealt to a creature. [deathtouch] = source had deathtouch,
     *  so any nonzero amount marks the target for the deathtouch destroy SBA. */
    data class DamageDealtToCard(
        val sourceCardId: ForgeCardId,
        val targetCardId: ForgeCardId,
        val amount: Int,
        val deathtouch: Boolean = false,
        val sourceKind: DamageSourceKind,
        val precedingZoneMoves: Int? = null,
    ) : GameEvent

    /** Damage was dealt to a player. */
    data class DamageDealtToPlayer(
        val sourceCardId: ForgeCardId,
        val targetSeatId: SeatId,
        val amount: Int,
        val sourceKind: DamageSourceKind,
        val changesLife: Boolean,
        val precedingZoneMoves: Int? = null,
    ) : GameEvent

    /** A player's life total changed. */
    data class LifeChanged(
        val seatId: SeatId,
        val oldLife: Int,
        val newLife: Int,
        /** The spell or ability whose cost paid this life, when it was paid as a cost. */
        val paidFor: CostPayer? = null,
        /** The hits before this loss caused it. A life payment, or an effect's own loss, is not damage. */
        val damage: Boolean = false,
        /** The card whose spell or ability changed the life total, or that gained it by lifelink. */
        val source: ForgeCardId? = null,
        /** The resolving ability that changed the life total; 0 for a spell or when nothing resolves. */
        val sourceAbilityForgeId: Int = 0,
        /** The gain is the lifelink of [source]'s own hit, not a separate effect of the same card. */
        val lifelink: Boolean = false,
    ) : GameEvent

    /** The spell or ability, possibly a mana ability, whose open cost payment paid life or a tap. */
    data class CostPayer(
        val cardId: ForgeCardId,
        val manaAbility: Boolean,
    )

    /** Attackers were declared. */
    data class AttackersDeclared(
        val attackerCardIds: List<ForgeCardId>,
        val seatId: SeatId,
    ) : GameEvent

    /** Blockers were declared. */
    data class BlockersDeclared(
        val blockerCardIds: List<ForgeCardId>,
        val seatId: SeatId,
    ) : GameEvent

    // -- Group A: zone-transition disambiguation --
    // These refine generic zone outcomes with operation-specific facts for
    // ZoneMoveLedger and the missing-move fallback.

    /** A legendary permanent was put into graveyard by the legend rule SBA.
     *  More specific than [CardDestroyed] — produces `SBA_LegendRule` category. */
    data class LegendRuleDeath(
        val cardId: ForgeCardId,
        val seatId: SeatId,
    ) : GameEvent

    /** A permanent was destroyed (BF→GY, not sacrifice).
     *  [sourceCardId] = host card of the ability that caused the destruction (for affectorId).
     *  [destruction] = destroy effect vs lethal-damage/deathtouch state-based action;
     *  drives the wire transfer category (`Destroy` vs `SBA_Damage`/`SBA_Deathtouch`). */
    data class CardDestroyed(
        val cardId: ForgeCardId,
        val seatId: SeatId,
        val sourceCardId: ForgeCardId? = null,
        val sourceAbilityForgeId: Int = 0,
        val destruction: DestructionCause = DestructionCause.Effect,
    ) : GameEvent

    /** A permanent was sacrificed (BF→GY via sacrifice effect). */
    data class CardSacrificed(
        val cardId: ForgeCardId,
        val seatId: SeatId,
        val sourceCardId: ForgeCardId? = null,
        val sourceAbilityForgeId: Int = 0,
        val costPayment: Boolean = false,
    ) : GameEvent

    /** A permanent was bounced (BF→Hand or BF→Library). */
    data class CardBounced(
        val cardId: ForgeCardId,
        val seatId: SeatId,
    ) : GameEvent

    /** A card was exiled (any zone → Exile).
     *  [sourceCardId] = the permanent that exiled this card, present only for
     *  source-linked "exile under this permanent" effects.
     *  When set, triggers [leyline.game.annotations.AnnotationBuilder.displayCardUnderCard] persistent annotation. */
    data class CardExiled(
        val cardId: ForgeCardId,
        val seatId: SeatId,
        val sourceCardId: ForgeCardId? = null,
        val fromBattlefield: Boolean = false,
    ) : GameEvent

    /** A card was discarded (Hand→GY). */
    data class CardDiscarded(
        val cardId: ForgeCardId,
        val seatId: SeatId,
    ) : GameEvent

    /** A card was milled (Library→GY). */
    data class CardMilled(
        val cardId: ForgeCardId,
        val seatId: SeatId,
        val sourceCardId: ForgeCardId? = null,
    ) : GameEvent

    /** A card was surveiled to graveyard (Library→GY via surveil).
     *  [sourceCardId] = host card of the ability that caused the surveil
     *  (e.g. Wary Thespian). Used to resolve the ability's instanceId for affectorId. */
    data class CardSurveiled(
        val cardId: ForgeCardId,
        val seatId: SeatId,
        val sourceCardId: ForgeCardId? = null,
    ) : GameEvent

    /** A spell was countered (Stack→GY without resolving).
     *  Not wired from a dedicated Forge event — inferred from zone pair. */
    data class SpellCountered(
        val cardId: ForgeCardId,
        val seatId: SeatId,
    ) : GameEvent

    /** A token was created.
     *  Wired from the token's GameEventCardChangeZone from no zone onto the battlefield.
     *  [sourceCardId] is the host card of the spell or ability that created it.
     *  [sourceAbilityForgeId] is non-zero when the source is a stack ability. */
    data class TokenCreated(
        val cardId: ForgeCardId,
        val seatId: SeatId,
        val sourceCardId: ForgeCardId? = null,
        val sourceAbilityForgeId: Int = 0,
    ) : GameEvent

    /** A token was destroyed (left the battlefield).
     *  Wired from GameEventCardChangeZone when card.isToken && from=Battlefield. */
    data class TokenDestroyed(
        val cardId: ForgeCardId,
        val seatId: SeatId,
    ) : GameEvent

    // -- Group A+: attachment events --

    /** A card was attached to a permanent or player. */
    data class CardAttached(
        val cardId: ForgeCardId,
        val target: AttachmentTarget,
        val seatId: SeatId,
    ) : GameEvent

    /** A card was detached from its target (aura falling off, equipment unequipped). */
    data class CardDetached(
        val cardId: ForgeCardId,
        val seatId: SeatId,
        val target: AttachmentTarget? = null,
        val invalidatingAbilityGrpId: Int = 0,
    ) : GameEvent

    // -- Group B: annotation-producing events --

    /** A scheme entered Command from the face-down scheme deck. */
    data class SchemeSetInMotion(
        val seatId: SeatId,
        val schemeGrpId: GrpId,
    ) : GameEvent

    /** A mana ability was activated and produced mana.
     *  Wired from GameEventManaAbilityActivated (fires in AbilityManaPart.produceMana).
     *  Used to attach mana-ability annotations to Sacrifice zone transfers (Treasure tokens).
     *  [floated] is true for a player's activation made while no cost was being paid and nothing
     *  was resolving, so the mana went to the pool for later; such an activation is reported in its
     *  own frame, naming [abilityGrpId] (0 when unknown). */
    data class ManaAbilityActivated(
        val cardId: ForgeCardId,
        val seatId: SeatId,
        val produced: String,
        val floated: Boolean = false,
        val abilityGrpId: Int = 0,
        val paymentConsumer: ManaPaymentConsumer? = null,
        /** Cost of a self-sacrificing producer whose units can outlive the current frame. */
        val sacrificeTapsSource: Boolean? = null,
    ) : GameEvent

    /** Root action whose cost was open when a mana ability produced mana. */
    data class ManaPaymentConsumer(
        val cardId: ForgeCardId,
        val rootAbilityForgeId: Int,
    )

    /** Counters added or removed on a card. [counterType] is the Forge enum name or a keyword title. */
    data class CountersChanged(
        val cardId: ForgeCardId,
        val counterType: String,
        val oldCount: Int,
        val newCount: Int,
        val affectorAbilityForgeId: Int = 0,
        val affectorCardId: ForgeCardId? = null,
        val precedingZoneMoves: Int? = null,
        val zoneId: Int? = null,
    ) : GameEvent

    /** Counters added or removed on a player. [counterType] uses the same names as [CountersChanged]. */
    data class PlayerCountersChanged(
        val seatId: SeatId,
        val counterType: String,
        val oldCount: Int,
        val newCount: Int,
    ) : GameEvent

    /** A card's power or toughness changed (pump, anthem, equipment, SBA). */
    data class PowerToughnessChanged(
        val cardId: ForgeCardId,
        val oldPower: Int,
        val newPower: Int,
        val oldToughness: Int,
        val newToughness: Int,
    ) : GameEvent

    /** A card changed state (DFC transform, flip, modal face switch).
     *  [newStateName] is the Forge CardStateName after the change.
     *  Detected by [GameEventCollector] from [GameEventCardStatsChanged]. */
    data class CardTransformed(
        val cardId: ForgeCardId,
        val newStateName: CardStateName,
    ) : GameEvent {
        /** Convenience — true when the card flipped to its back face. */
        val isBackSide: Boolean get() = newStateName == CardStateName.Backside
    }

    /**
     * A player's library was shuffled. [zoneMovesBefore] is the number of the frame's zone moves made
     * before the shuffle, which places it among them; null when unknown. [arrivalCardIds] are cards
     * that entered the library in the diff just before this shuffle; their [retiredIds] are deleted
     * with it. [affectorInstanceId] fixes the affector when the shuffle follows its resolution's diff.
     */
    data class LibraryShuffled(
        val seatId: SeatId,
        val oldIds: List<Int> = emptyList(),
        val newIds: List<Int> = emptyList(),
        val affectorCardId: ForgeCardId? = null,
        val zoneMovesBefore: Int? = null,
        val arrivalCardIds: Set<ForgeCardId> = emptySet(),
        val retiredIds: List<Int> = emptyList(),
        val affectorInstanceId: InstanceId? = null,
    ) : GameEvent

    /** A player flipped a coin while resolving a spell or ability. */
    data class CoinFlipped(
        val flipperSeatId: SeatId,
        val sourceCardId: ForgeCardId,
        val abilityForgeId: Int,
        val abilityGrpId: Int,
        /** The `CoinFlipResult` code: [WON] or [LOST]. */
        val result: Int,
    ) : GameEvent {
        companion object {
            const val WON = 1
            const val LOST = 2
        }
    }

    /** One die a player rolled, once its result is final. */
    data class DieRolled(
        val rollerSeatId: SeatId,
        val faces: Int,
        val naturalResult: Int,
        val result: Int,
        val ignored: Boolean,
        /** The resolving ability that rolled, or 0. */
        val abilityForgeId: Int = 0,
        /**
         * The card that rolled when no resolving ability did: a resolving spell, a card whose cost asks for the
         * roll, or the source of a mana ability used while something else resolves.
         */
        val sourceCardId: ForgeCardId? = null,
    ) : GameEvent

    /** A player scried (looked at top N, put some on top / some on bottom). */
    data class Scry(
        val seatId: SeatId,
        val topIds: List<Int>,
        val bottomIds: List<Int>,
    ) : GameEvent

    /** A player surveilled (looked at top N, put some in library / some in graveyard). */
    data class Surveil(
        val seatId: SeatId,
        val libraryIds: List<Int>,
        val graveyardIds: List<Int>,
    ) : GameEvent

    // -- Group B+: reveal events --
    // Not from EventBus — captured via InteractivePromptBridge.drainReveals()
    // in PlayerController.reveal() override.

    /** A callback made cards visible to one viewer, either publicly or through a private look. */
    data class CardsRevealed(
        val cardIds: List<ForgeCardId>,
        val ownerSeatId: SeatId,
        val viewerSeatId: SeatId,
        val sourceZone: RevealZone? = null,
        val sourceCardId: ForgeCardId? = null,
        val lookOnly: Boolean = false,
    ) : GameEvent

    /** RevealedCard proxies removed after reveal-choose resolution. */
    data class RevealProxiesDeleted(
        val proxyInstanceIds: List<InstanceId>,
    ) : GameEvent

    /** A permanent's controller changed (steal effect or revert).
     *  Fires both on steal (Claim the Firstborn) and on revert (end of turn). */
    data class ControllerChanged(
        val cardId: ForgeCardId,
        val oldControllerSeatId: SeatId,
        val newControllerSeatId: SeatId,
    ) : GameEvent

    // -- Group C: combat enrichment --

    /** Combat phase ended — signal to clear combat state. */
    data object CombatEnded : GameEvent

    // -- Group D: phase/turn events --

    /** A new turn began for [seatId], before its first step. */
    data class TurnStarted(
        val seatId: SeatId,
    ) : GameEvent

    /** Phase or step changed. Wired from GameEventTurnPhase.
     *  [phase] and [step] are proto enum ordinals (Phase/Step from messages.proto). */
    data class PhaseChanged(
        val seatId: SeatId,
        val phase: Int,
        val step: Int,
    ) : GameEvent
}

/** Returns the event's combat source fact, or null when the event is not damage. */
internal fun GameEvent.combatDamageFact(): Boolean? =
    if (this is GameEvent.DamageDealtToCard) {
        sourceKind == DamageSourceKind.Combat
    } else if (this is GameEvent.DamageDealtToPlayer) {
        sourceKind == DamageSourceKind.Combat
    } else {
        null
    }

/** The ability whose resolution contains the event at [index]: the next one to finish resolving. */
internal fun List<GameEvent>.nextResolvedAbility(index: Int): GameEvent.SpellResolved? =
    asSequence()
        .drop(index + 1)
        .filterIsInstance<GameEvent.SpellResolved>()
        .firstOrNull { it.isTrigger || it.isAbility }

/** The ability of the source card that caused the [GameEvent.LibraryShuffled] at [index], if an ability did. */
internal fun List<GameEvent>.abilityShuffling(index: Int): GameEvent.SpellResolved? =
    nextResolvedAbility(index)?.takeIf { it.cardId == (this[index] as? GameEvent.LibraryShuffled)?.affectorCardId }

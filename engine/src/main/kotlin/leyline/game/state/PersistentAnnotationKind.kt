package leyline.game.state

import forge.game.phase.PhaseType
import leyline.bridge.CompanionAction
import leyline.bridge.types.SeatId
import leyline.game.annotations.AnnotationConstants
import leyline.game.annotations.SeatDesignation
import leyline.game.codes.DetailKeys
import leyline.game.mapping.ZoneIds
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/**
 * Per-frame context the persistent-annotation lifecycle reads — phase /
 * active-player for turn-boundary expiries (EZTT, DamagedThisTurn), plus
 * battlefield membership for "card-left-play" expiries (ColorProduction).
 *
 * Built fresh per Diff GSM by [leyline.game.mapping.StateMapper] from the
 * current snapshot + bridge.
 */
data class FrameContext(
    val phase: PhaseType?,
    val activePlayerSeat: SeatId,
    /** Instance ids currently on the battlefield zone in `cur` snapshot. */
    val battlefieldIids: Set<Int>,
    /** Per-iid controller from `cur` snapshot — drives per-controller expiry
     *  gates. Map omits iids not present in `cur.boundCards` (cards already
     *  off-objects); EZTT treats unknown-controller as "expire on any Upkeep"
     *  to prevent stale accumulation. */
    val controllerOf: Map<Int, SeatId>,
    /** Instance ids currently on the stack — drives TriggeringObject expiry
     *  (the row sticks while its ability is on the stack and prunes when the
     *  ability iid is no longer present). Includes both card spells and
     *  Ability gameObjects in zone 27. */
    val stackIids: Set<Int> = emptySet(),
    /** Stack ability iids resolving in this frame. Forge can fire the resolve
     *  event before removing the Ability object from the live stack snapshot;
     *  this set lets lifecycle pruning still delete TriggeringObject in the
     *  resolution GSM. */
    val resolvingStackIids: Set<Int> = emptySet(),
    /** Authoritative set of legal DisplayCardUnderCard affectors for this frame.
     *  Null disables this lifecycle check for unit callers without a full frame. */
    val displayCardAffectors: Set<Int>? = null,
    /** Exile identities eligible to appear under a host. */
    val displayCardExileIds: Set<Int>? = null,
    /** Drop generated keyword definitions when their graveyard grants end. */
    val retiredDynamicAbilities: Set<Int> = emptySet(),
    /** Pending-holder iid to live stack-ability iid transitions for delayed effects. */
    val delayedTriggerAffectorReplacements: Map<Int, Int> = emptyMap(),
    /** A new turn replaces registrations scoped to the previous turn. */
    val turnChanged: Boolean = false,
    /** Object identities retired by zone handoffs or token deletions in this frame. */
    val retiredInstanceIds: List<Int> = emptyList(),
) {
    companion object {
        /** No-op context — phase=null, empty battlefield, empty stack, empty
         *  controller map. No [PersistentAnnotationKind.shouldExpire] row fires
         *  under it (EZTT gates on phase==UPKEEP, ColorProduction on
         *  iid-not-in-BF, TriggeringObject on iid-not-in-Stack — all of which
         *  are true here, but only matter when their rows exist in active).
         *  Used by legacy tests that don't exercise lifecycle expiry. */
        val INERT: FrameContext =
            FrameContext(
                phase = null,
                activePlayerSeat = SeatId(1),
                battlefieldIids = emptySet(),
                controllerOf = emptyMap(),
                stackIids = emptySet(),
            )
    }
}

/**
 * One persistent-annotation kind. Encapsulates everything
 * [PersistentAnnotationStore.computeBatch] needs to know about a kind:
 *
 *  - [matches] — does an existing active row belong to this kind?
 *  - [identityKey] — dedup key for upsert dispatch (null for kinds whose
 *    rows aren't upserted, e.g. EZTT which arrives via the transfer-originated
 *    pipeline and is removed by [shouldExpire]).
 *  - [pruneStale] — when true, active rows of this kind whose identity isn't
 *    in this frame's incoming set get pruned (full-replacement upsert).
 *  - [collisionStrategy] — how to handle an incoming row whose identity
 *    collides with an existing row.
 *  - [shouldExpire] — turn-boundary / off-zone expiry rule. EZTT fires at
 *    Upkeep; ColorProduction fires when the source iid leaves the
 *    battlefield. Returns false by default — most kinds don't auto-expire.
 *
 * Replaces the per-kind `upsertX(...)` parallel branches in [PersistentAnnotationStore].
 * Adding a new kind is now a row in [PersistentAnnotationKinds.all].
 */
sealed interface PersistentAnnotationKind {
    val name: String
    val pruneStale: Boolean
    val collisionStrategy: CollisionStrategy

    fun matches(ann: AnnotationInfo): Boolean

    fun identityKey(ann: AnnotationInfo): Any?

    /** Whether an updated row keeps its persistent id instead of delete-and-recreate. */
    fun preserveIdOnChange(ann: AnnotationInfo): Boolean = false

    fun shouldExpire(
        ann: AnnotationInfo,
        frame: FrameContext,
    ): Boolean = false
}

/** Strategy for upsert collisions where an incoming row's identity matches an
 *  existing active row's identity. */
enum class CollisionStrategy {
    /** Active row stays — incoming row is dropped. Used by ModifiedType-for-crew,
     *  TemporaryPermanent, and DelayedTriggerAffectees. */
    KEEP_EXISTING,

    /** Active row gets replaced when its detail list differs from the incoming row's.
     *  AbilityWordActive (value updates), CrewedThisTurn (which vehicles this turn),
     *  Designation kinds (PreparedCopyZcid swaps), and TargetSpec (target or
     *  distribution changes within one group). */
    REPLACE_IF_CHANGED,
}

private fun designationTypeOf(ann: AnnotationInfo): Int? =
    ann.detailsList
        .firstOrNull { it.key == DetailKeys.DESIGNATION_TYPE && it.valueInt32Count > 0 }
        ?.getValueInt32(0)

private fun firstAffectedId(ann: AnnotationInfo): Int = ann.affectedIdsList.firstOrNull() ?: 0

private fun int32Detail(
    ann: AnnotationInfo,
    key: String,
): Int? =
    ann.detailsList
        .firstOrNull { it.key == key && it.valueInt32Count > 0 }
        ?.getValueInt32(0)

private fun numericDetail(
    ann: AnnotationInfo,
    key: String,
): Int? =
    ann.detailsList
        .firstOrNull { it.key == key && (it.valueInt32Count > 0 || it.valueUint32Count > 0) }
        ?.let { detail ->
            when {
                detail.valueInt32Count > 0 -> detail.getValueInt32(0)
                detail.valueUint32Count > 0 -> detail.getValueUint32(0)
                else -> null
            }
        }

private fun stringDetail(
    ann: AnnotationInfo,
    key: String,
): String? =
    ann.detailsList
        .firstOrNull { it.key == key && it.valueStringCount > 0 }
        ?.getValueString(0)

data object DungeonStatusKind : PersistentAnnotationKind {
    override val name = "DungeonStatus"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.DungeonStatus in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any = ann.affectorId

    override fun preserveIdOnChange(ann: AnnotationInfo): Boolean = true
}

/**
 * Counter rows. [PersistentAnnotationStore.computeBatch] applies them itself: a row keeps its ID
 * and counter identity while its count changes. It ends at zero or when its object retires.
 */
data object CounterKind : PersistentAnnotationKind {
    override val name = "Counter"
    override val pruneStale = false
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun preserveIdOnChange(ann: AnnotationInfo): Boolean = true

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.Counter_803b in ann.typeList

    // protocol: Counter.lifecycle
    override fun shouldExpire(
        ann: AnnotationInfo,
        frame: FrameContext,
    ): Boolean = ann.affectedIdsList.any { it in frame.retiredInstanceIds }

    override fun identityKey(ann: AnnotationInfo): Any? {
        val iid = ann.affectedIdsList.firstOrNull() ?: return null
        val ctype = int32Detail(ann, DetailKeys.COUNTER_TYPE) ?: return null
        return iid to ctype
    }
}

data object AbilityWordActiveKind : PersistentAnnotationKind {
    // protocol: AbilityWordActive.update-in-place
    private val stableNames =
        setOf(
            "Opus",
            "Void",
            "ToSolveCondition",
            "LifeGainedThisTurn",
            "LifeLostThisTurn",
            "TimesDescendedThisTurn",
            "NumberOfColorlessPermanents",
            "NumberOfHalflingsYouControl",
            "NumberOfLegendaryEnchantmentsYouControl",
        )

    override val name = "AbilityWordActive"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.AbilityWordActive in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any {
        val name = stringDetail(ann, DetailKeys.ABILITY_WORD_NAME).orEmpty()
        return if (name == "Opus" || name == "Void" || name in SeatDesignation.abilityWordNames) {
            listOf(ann.affectorId, name)
        } else {
            listOf(
                ann.affectorId,
                firstAffectedId(ann),
                name,
                numericDetail(ann, DetailKeys.ABILITY_GRP_ID_UPPER) ?: 0,
            )
        }
    }

    override fun preserveIdOnChange(ann: AnnotationInfo): Boolean =
        stringDetail(ann, DetailKeys.ABILITY_WORD_NAME).let {
            it in stableNames || it in SeatDesignation.abilityWordNames
        }
}

data object QualificationKind : PersistentAnnotationKind {
    override val name = "Qualification"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.Qualification in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any =
        listOf(
            ann.affectorId,
            ann.affectedIdsList,
            numericDetail(ann, DetailKeys.GRPID) ?: 0,
            numericDetail(ann, DetailKeys.QUALIFICATION_TYPE) ?: 0,
            numericDetail(ann, DetailKeys.SOURCE_PARENT) ?: 0,
        )
}

data object CrewedThisTurnKind : PersistentAnnotationKind {
    override val name = "CrewedThisTurn"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.CrewedThisTurn in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any = ann.affectorId
}

data object SaddledThisTurnKind : PersistentAnnotationKind {
    override val name = "SaddledThisTurn"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.SaddledThisTurn in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any = ann.affectorId
}

data object ModifiedTypeForCrewKind : PersistentAnnotationKind {
    override val name = "ModifiedTypeForCrew"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.KEEP_EXISTING

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.ModifiedType in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

data object TemporaryPermanentKind : PersistentAnnotationKind {
    override val name = "TemporaryPermanent"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.KEEP_EXISTING

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.TemporaryPermanent in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any {
        val firstAffected = ann.affectedIdsList.firstOrNull()
        return firstAffected ?: ann.affectorId
    }
}

data object DelayedTriggerAffecteesKind : PersistentAnnotationKind {
    override val name = "DelayedTriggerAffectees"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.KEEP_EXISTING

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.DelayedTriggerAffectees in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any = ann.affectorId
}

data object TargetSpecKind : PersistentAnnotationKind {
    override val name = "TargetSpec"
    override val pruneStale = false
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.TargetSpec in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any {
        val index = int32Detail(ann, DetailKeys.INDEX) ?: 0
        val originalStack = int32Detail(ann, DetailKeys.PROMPT_PARAMETERS)
        return if (originalStack == null || originalStack == ann.affectorId) {
            ann.affectorId to index
        } else {
            Triple(ann.affectorId, index, originalStack)
        }
    }

    fun animationTargetSpec(
        ann: AnnotationInfo,
        owners: Map<Pair<Int, Int>, Int>,
    ): AnnotationInfo? {
        val stack = int32Detail(ann, DetailKeys.PROMPT_PARAMETERS) ?: return null
        val target = ann.affectedIdsList.singleOrNull() ?: return null
        val owner = owners[stack to target] ?: return null
        return when (ann.affectorId) {
            owner -> ann
            stack -> ann.toBuilder().setAffectorId(owner).build()
            else -> null
        }
    }

    override fun preserveIdOnChange(ann: AnnotationInfo): Boolean = true

    override fun shouldExpire(
        ann: AnnotationInfo,
        frame: FrameContext,
    ): Boolean =
        frame.phase != null &&
            (ann.affectorId !in frame.stackIids || ann.affectorId in frame.resolvingStackIids)
}

/** One prediction per stack object, fixed when published and retired when the object leaves the stack. */
data object PredictedDirectDamageKind : PersistentAnnotationKind {
    override val name = "PredictedDirectDamage"
    override val pruneStale = false
    override val collisionStrategy = CollisionStrategy.KEEP_EXISTING

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.PredictedDirectDamage in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any = ann.affectorId

    override fun shouldExpire(
        ann: AnnotationInfo,
        frame: FrameContext,
    ): Boolean =
        frame.phase != null &&
            (ann.affectorId !in frame.stackIids || ann.affectorId in frame.resolvingStackIids)
}

data object MutateLayeredEffectKind : PersistentAnnotationKind {
    override val name = "MutateLayeredEffect"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.LayeredEffect in ann.typeList &&
            int32Detail(ann, DetailKeys.ABILITY_GRP_ID) == leyline.game.data.KeywordAbilityIds.MUTATE

    override fun identityKey(ann: AnnotationInfo): Any = ann.affectorId to firstAffectedId(ann)
}

data object PreparedDesignationKind : PersistentAnnotationKind {
    override val name = "PreparedDesignation"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.Designation in ann.typeList &&
            designationTypeOf(ann) == AnnotationConstants.DESIGNATION_TYPE_PREPARED

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

data object PlottedDesignationKind : PersistentAnnotationKind {
    override val name = "PlottedDesignation"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.Designation in ann.typeList &&
            designationTypeOf(ann) == AnnotationConstants.DESIGNATION_TYPE_PLOTTED

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

data object CommanderDesignationKind : PersistentAnnotationKind {
    override val name = "CommanderDesignation"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.Designation in ann.typeList &&
            designationTypeOf(ann) == AnnotationConstants.DESIGNATION_TYPE_COMMANDER

    override fun identityKey(ann: AnnotationInfo): Any {
        val affected = firstAffectedId(ann)
        val grpId = int32Detail(ann, DetailKeys.GRPID) ?: 0
        return if (ann.affectorId in 1..4 && affected == ann.affectorId) {
            "player" to (ann.affectorId to grpId)
        } else {
            "object" to affected
        }
    }
}

data object CompanionDesignationKind : PersistentAnnotationKind {
    override val name = "CompanionDesignation"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.Designation in ann.typeList && designationTypeOf(ann) == CompanionAction.DESIGNATION_TYPE

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

data object BattleProtectorDesignationKind : PersistentAnnotationKind {
    override val name = "BattleProtectorDesignation"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.Designation in ann.typeList &&
            designationTypeOf(ann) == AnnotationConstants.DESIGNATION_TYPE_BATTLE_PROTECTOR

    override fun identityKey(ann: AnnotationInfo): Any = ann.affectorId
}

data object SaddledDesignationKind : PersistentAnnotationKind {
    override val name = "SaddledDesignation"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.Designation in ann.typeList &&
            designationTypeOf(ann) == AnnotationConstants.DESIGNATION_TYPE_SADDLED

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

data object SuspectedDesignationKind : PersistentAnnotationKind {
    override val name = "SuspectedDesignation"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.Designation in ann.typeList &&
            designationTypeOf(ann) == AnnotationConstants.DESIGNATION_TYPE_SUSPECTED

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

data object SolvedDesignationKind : PersistentAnnotationKind {
    override val name = "SolvedDesignation"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.Designation in ann.typeList &&
            designationTypeOf(ann) == AnnotationConstants.DESIGNATION_TYPE_SOLVED

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

data object LeftUnlockedDesignationKind : PersistentAnnotationKind {
    override val name = "LeftUnlockedDesignation"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.Designation in ann.typeList &&
            designationTypeOf(ann) == AnnotationConstants.DESIGNATION_TYPE_LEFT_UNLOCKED

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

data object RightUnlockedDesignationKind : PersistentAnnotationKind {
    override val name = "RightUnlockedDesignation"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.Designation in ann.typeList &&
            designationTypeOf(ann) == AnnotationConstants.DESIGNATION_TYPE_RIGHT_UNLOCKED

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

data object ManaCreatureDesignationKind : PersistentAnnotationKind {
    override val name = "ManaCreatureDesignation"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.Designation in ann.typeList &&
            designationTypeOf(ann) == AnnotationConstants.DESIGNATION_TYPE_MANA_CREATURE

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

/** Lasting player designation (city's blessing, enduring story), independent of its source permanents. */
data object SeatDesignationKind : PersistentAnnotationKind {
    override val name = "SeatDesignation"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.Designation in ann.typeList &&
            designationTypeOf(ann) in SeatDesignation.designationTypes

    override fun identityKey(ann: AnnotationInfo): Any = listOf(ann.affectorId, designationTypeOf(ann))
}

/** The monarch: one row for the game, which names the new player when the title moves. */
data object MonarchDesignationKind : PersistentAnnotationKind {
    override val name = "MonarchDesignation"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.Designation in ann.typeList &&
            designationTypeOf(ann) == AnnotationConstants.DESIGNATION_TYPE_MONARCH

    override fun identityKey(ann: AnnotationInfo): Any = AnnotationConstants.DESIGNATION_TYPE_MONARCH

    override fun preserveIdOnChange(ann: AnnotationInfo): Boolean = true
}

/** Persistent player-owned speed state. */
data object PlayerSpeedDesignationKind : PersistentAnnotationKind {
    override val name = "PlayerSpeedDesignation"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.Designation in ann.typeList &&
            designationTypeOf(ann) == AnnotationConstants.DESIGNATION_TYPE_PLAYER_SPEED

    override fun identityKey(ann: AnnotationInfo): Any = ann.affectorId

    override fun preserveIdOnChange(ann: AnnotationInfo): Boolean = true
}

/**
 * Persistent `FaceDown` annotation for face-down disguise creatures on the
 * battlefield. Carries `REASON=6` (Disguise) + `abilityGrpId=307`
 * (Disguise BaseId) detail keys. Lives across the card's entire face-down
 * residence on the battlefield; pruned when the card flips face-up
 * (`Special_TurnFaceUp_add3`) or leaves the battlefield.
 */
data object FaceDownDisguiseKind : PersistentAnnotationKind {
    override val name = "FaceDownDisguise"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean {
        if (AnnotationType.FaceDown !in ann.typeList) return false
        val reason =
            ann.detailsList
                .firstOrNull { it.key == leyline.game.codes.DetailKeys.REASON_UPPER }
                ?.valueInt32List
                ?.firstOrNull() ?: return false
        return reason == AnnotationConstants.FACEDOWN_REASON_DISGUISE
    }

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

/** Persistent `FaceDown` annotation for a foretold card in exile. */
data object FaceDownForetellKind : PersistentAnnotationKind {
    override val name = "FaceDownForetell"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean {
        if (AnnotationType.FaceDown !in ann.typeList) return false
        val reason =
            ann.detailsList
                .firstOrNull { it.key == leyline.game.codes.DetailKeys.REASON_UPPER }
                ?.valueInt32List
                ?.firstOrNull() ?: return false
        return reason == AnnotationConstants.FACEDOWN_REASON_FORETELL
    }

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

/** Persistent suppression while a foretold card remains face down in exile. */
data object ForetellSuppressedKind : PersistentAnnotationKind {
    override val name = "ForetellSuppressed"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.SuppressedPowerAndToughness in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

data object FaceDownCloakKind : PersistentAnnotationKind {
    override val name = "FaceDownCloak"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean {
        if (AnnotationType.FaceDown !in ann.typeList) return false
        val reason =
            ann.detailsList
                .firstOrNull { it.key == leyline.game.codes.DetailKeys.REASON_UPPER }
                ?.valueInt32List
                ?.firstOrNull() ?: return false
        return reason == AnnotationConstants.FACEDOWN_REASON_CLOAK
    }

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

data object FaceDownManifestDreadKind : PersistentAnnotationKind {
    override val name = "FaceDownManifestDread"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean {
        if (AnnotationType.FaceDown !in ann.typeList) return false
        val reason =
            ann.detailsList
                .firstOrNull { it.key == leyline.game.codes.DetailKeys.REASON_UPPER }
                ?.valueInt32List
                ?.firstOrNull() ?: return false
        return reason == AnnotationConstants.FACEDOWN_REASON_MANIFEST_DREAD
    }

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

/**
 * Game-scope Day/Night state designation. Single row per game — Day and Night
 * are mutually exclusive, and the row carries a running `ActivePlayerSpellCount`
 * tally that updates each GSM. At a flip, the outgoing state's row is pruned
 * (lands in `diffDeletedPersistentAnnotationIds`) and the incoming state's row
 * gets a fresh persistent id.
 *
 * Identity key collapses both 10 and 11 to a constant so the row replaces in
 * place across a flip — APSC ticks become detail-list updates under
 * REPLACE_IF_CHANGED, and a Day↔Night flip looks like a designation-type
 * change on the same identity.
 */
data object DayNightDesignationKind : PersistentAnnotationKind {
    override val name = "DayNightDesignation"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.Designation in ann.typeList &&
            firstAffectedId(ann) == 0 &&
            designationTypeOf(ann).let {
                it == AnnotationConstants.DESIGNATION_TYPE_DAY ||
                    it == AnnotationConstants.DESIGNATION_TYPE_NIGHT
            }

    override fun identityKey(ann: AnnotationInfo): Any = "DayNight"
}

/**
 * Pure-snapshot persistent annotation: card-entered-zone-this-turn marker.
 * Does NOT participate in upsert dispatch — rows arrive via the transfer-
 * originated pipeline, one EZTT per zone-transfer destination.
 *
 * MTG rule: "entered this turn" markers expire at the start of the
 * controller's next turn. Our hook is the Upkeep step plus a controller
 * match — `controllerOf[iid] == activePlayerSeat` at `phase == UPKEEP`.
 * Cards no longer present in `frame.controllerOf` (already off-objects)
 * expire on any Upkeep so stale rows don't pin in the persistent set.
 */
data object EnteredZoneThisTurnKind : PersistentAnnotationKind {
    override val name = "EnteredZoneThisTurn"
    override val pruneStale = false
    override val collisionStrategy = CollisionStrategy.KEEP_EXISTING

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.EnteredZoneThisTurn in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any? = null

    override fun shouldExpire(
        ann: AnnotationInfo,
        frame: FrameContext,
    ): Boolean {
        if (ann.affectorId == ZoneIds.STACK && ann.affectedIdsList.any { it in frame.resolvingStackIids }) {
            return true
        }
        val phase = frame.phase ?: return false
        if (phase != PhaseType.UPKEEP) return false
        val affected = ann.affectedIdsList.firstOrNull() ?: return false
        val controller = frame.controllerOf[affected]
        // Known controller: gate on activePlayer == controller. Unknown
        // controller (card already off-objects): expire on any Upkeep — the
        // protocol doesn't care about a marker on an iid the client no
        // longer tracks, and leaving it pinned grows the persistent set.
        return controller == null || controller == frame.activePlayerSeat
    }
}

data object EtbReplacementEffectKind : PersistentAnnotationKind {
    override val name = "EtbReplacementEffect"
    override val pruneStale = false
    override val collisionStrategy = CollisionStrategy.KEEP_EXISTING

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.forNumber(62) in ann.typeList &&
            int32Detail(ann, DetailKeys.REPLACEMENT_SOURCE_ZCID) != null

    override fun identityKey(ann: AnnotationInfo): Any? = null

    override fun shouldExpire(
        ann: AnnotationInfo,
        frame: FrameContext,
    ): Boolean = ann.affectedIdsList.any { it in frame.battlefieldIids }
}

/**
 * Source color-production marker. Upserted from the current battlefield mana
 * sources, and removed when the source leaves or stops producing mana.
 */
data object ColorProductionKind : PersistentAnnotationKind {
    override val name = "ColorProduction"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.ColorProduction in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any? = ann.affectedIdsList.firstOrNull()

    override fun shouldExpire(
        ann: AnnotationInfo,
        frame: FrameContext,
    ): Boolean {
        val sourceIid = ann.affectedIdsList.firstOrNull() ?: return false
        return sourceIid !in frame.battlefieldIids
    }
}

data object LinkInfoChoiceKind : PersistentAnnotationKind {
    override val name = "LinkInfoChoice"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.LinkInfo in ann.typeList &&
            int32Detail(ann, DetailKeys.LINK_TYPE) == 3

    override fun identityKey(ann: AnnotationInfo): Any = ann.affectorId to stringDetail(ann, DetailKeys.CHOOSE_LINK_TYPE).orEmpty()
}

data object LinkInfoStackAbilityKind : PersistentAnnotationKind {
    override val name = "LinkInfoStackAbility"
    override val pruneStale = false
    override val collisionStrategy = CollisionStrategy.KEEP_EXISTING

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.LinkInfo in ann.typeList &&
            int32Detail(ann, DetailKeys.LINK_TYPE) == 2

    override fun identityKey(ann: AnnotationInfo): Any? = null

    override fun shouldExpire(
        ann: AnnotationInfo,
        frame: FrameContext,
    ): Boolean = ann.affectorId !in frame.stackIids || ann.affectorId in frame.resolvingStackIids
}

data object ClassLevelKind : PersistentAnnotationKind {
    override val name = "ClassLevel"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.ClassLevel in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

data object ManaDetailsKind : PersistentAnnotationKind {
    override val name = "ManaDetails"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.ManaDetails in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any = ann.affectorId to firstAffectedId(ann)
}

data object RingBearerKind : PersistentAnnotationKind {
    override val name = "RingBearer"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean =
        AnnotationType.Designation in ann.typeList &&
            int32Detail(ann, DetailKeys.DESIGNATION_TYPE) == AnnotationConstants.DESIGNATION_TYPE_RING_BEARER

    override fun identityKey(ann: AnnotationInfo): Any = ann.affectorId
}

data object LoyaltyActivationsRemainingKind : PersistentAnnotationKind {
    override val name = "LoyaltyActivationsRemaining"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.LoyaltyActivationsRemaining in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)

    override fun shouldExpire(
        ann: AnnotationInfo,
        frame: FrameContext,
    ): Boolean = frame.turnChanged
}

data object AbilityExhaustedKind : PersistentAnnotationKind {
    override val name = "AbilityExhausted"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.AbilityExhausted in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann) to (int32Detail(ann, DetailKeys.ABILITY_GRP_ID_UPPER) ?: 0)

    override fun shouldExpire(
        ann: AnnotationInfo,
        frame: FrameContext,
    ): Boolean {
        val sourceIid = firstAffectedId(ann)
        return sourceIid != 0 && sourceIid !in frame.controllerOf
    }
}

/**
 * Pure-snapshot persistent annotation: the "trigger ↔ source" link drawn by
 * the client as a glowing arrow. One row per ability instance on the stack,
 * carrying the source permanent (or stack object, for cascade/copy) the
 * ability triggered from.
 *
 * Lifecycle: emitted once when the ability appears on the stack (snap-diff
 * or event-driven path), expires when the ability iid is no longer in the
 * stack zone — same hook the client uses to drop the rendered arrow.
 */
data object TriggeringObjectKind : PersistentAnnotationKind {
    override val name = "TriggeringObject"
    override val pruneStale = false
    override val collisionStrategy = CollisionStrategy.KEEP_EXISTING

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.TriggeringObject in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any? = null

    override fun shouldExpire(
        ann: AnnotationInfo,
        frame: FrameContext,
    ): Boolean = ann.affectorId !in frame.stackIids || ann.affectorId in frame.resolvingStackIids
}

/** Imprint rows are rebuilt from current membership. The store records which rows it created here. */
data object ImprintDisplayKind : PersistentAnnotationKind {
    override val name = "ImprintDisplay"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.KEEP_EXISTING

    override fun matches(ann: AnnotationInfo): Boolean = DisplayCardUnderCardKind.matches(ann)

    override fun identityKey(ann: AnnotationInfo): Any = ann.affectorId to ann.affectedIdsList
}

data object DisplayCardUnderCardKind : PersistentAnnotationKind {
    override val name = "DisplayCardUnderCard"
    override val pruneStale = false
    override val collisionStrategy = CollisionStrategy.KEEP_EXISTING

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.DisplayCardUnderCard in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any? = null

    override fun shouldExpire(
        ann: AnnotationInfo,
        frame: FrameContext,
    ): Boolean =
        frame.displayCardAffectors?.let { ann.affectorId !in it } == true ||
            frame.displayCardExileIds?.let { exiled -> ann.affectedIdsList.none(exiled::contains) } == true
}

data object CardRevealedKind : PersistentAnnotationKind {
    override val name = "CardRevealed"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.CardRevealed in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

data object InstanceRevealedToOpponentKind : PersistentAnnotationKind {
    override val name = "InstanceRevealedToOpponent"
    override val pruneStale = true
    override val collisionStrategy = CollisionStrategy.KEEP_EXISTING

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.InstanceRevealedToOpponent in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any = firstAffectedId(ann)
}

data object DynamicAbilityKind : PersistentAnnotationKind {
    override val name = "DynamicAbility"
    override val pruneStale = false
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.DynamicAbility in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Int? = int32Detail(ann, DetailKeys.GRPID)

    override fun shouldExpire(
        ann: AnnotationInfo,
        frame: FrameContext,
    ): Boolean = identityKey(ann) in frame.retiredDynamicAbilities
}

data object CastingTimeOptionKind : PersistentAnnotationKind {
    override val name = "CastingTimeOption"
    override val pruneStale = false
    override val collisionStrategy = CollisionStrategy.REPLACE_IF_CHANGED

    override fun matches(ann: AnnotationInfo): Boolean = AnnotationType.CastingTimeOption in ann.typeList

    override fun identityKey(ann: AnnotationInfo): Any = ann.affectorId

    override fun shouldExpire(
        ann: AnnotationInfo,
        frame: FrameContext,
    ): Boolean = ann.affectorId !in frame.stackIids || ann.affectorId in frame.resolvingStackIids
}

object PersistentAnnotationKinds {
    /**
     * Upsert-path kinds — rows are identity-keyed, dispatched by
     * [PersistentAnnotationStore.computeBatch]'s mechanic upsert pass. Order
     * matches the legacy step-3 ordering so frame-local id allocation stays
     * stable across the migration.
     */
    val upsertable: List<PersistentAnnotationKind> =
        listOf(
            CounterKind,
            DungeonStatusKind,
            AbilityWordActiveKind,
            QualificationKind,
            CrewedThisTurnKind,
            SaddledThisTurnKind,
            ModifiedTypeForCrewKind,
            TemporaryPermanentKind,
            DelayedTriggerAffecteesKind,
            ImprintDisplayKind,
            CardRevealedKind,
            InstanceRevealedToOpponentKind,
            TargetSpecKind,
            PredictedDirectDamageKind,
            MutateLayeredEffectKind,
            ColorProductionKind,
            LinkInfoChoiceKind,
            ManaDetailsKind,
            ClassLevelKind,
            AbilityExhaustedKind,
            LoyaltyActivationsRemainingKind,
            RingBearerKind,
            PreparedDesignationKind,
            PlottedDesignationKind,
            CommanderDesignationKind,
            CompanionDesignationKind,
            BattleProtectorDesignationKind,
            SaddledDesignationKind,
            SuspectedDesignationKind,
            SolvedDesignationKind,
            LeftUnlockedDesignationKind,
            RightUnlockedDesignationKind,
            ManaCreatureDesignationKind,
            PlayerSpeedDesignationKind,
            SeatDesignationKind,
            MonarchDesignationKind,
            DayNightDesignationKind,
            FaceDownForetellKind,
            ForetellSuppressedKind,
            FaceDownDisguiseKind,
            FaceDownCloakKind,
            FaceDownManifestDreadKind,
        )

    /** Lifecycle-only kinds — pass through pure-append in the transfer pipeline,
     *  removed only when [PersistentAnnotationKind.shouldExpire] fires. */
    val lifecycleOnly: List<PersistentAnnotationKind> =
        listOf(
            EnteredZoneThisTurnKind,
            EtbReplacementEffectKind,
            CastingTimeOptionKind,
            DynamicAbilityKind,
            TriggeringObjectKind,
            LinkInfoStackAbilityKind,
            DisplayCardUnderCardKind,
        )

    /** Casting options retire before target rows when their spell leaves the stack. */
    val all: List<PersistentAnnotationKind> =
        listOf(CastingTimeOptionKind) + (upsertable + lifecycleOnly).filterNot { it === CastingTimeOptionKind }
}

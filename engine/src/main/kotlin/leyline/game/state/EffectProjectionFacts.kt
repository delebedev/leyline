package leyline.game.state

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import kotlin.ConsistentCopyVisibility

/**
 * Immutable synthetic-effect observation for one projection cut.
 *
 * The shell owns materialization. Projection receives only stable Forge ids,
 * values, and pre-resolved static metadata; instance/effect ids remain
 * tentative projection state so their allocation order stays unchanged.
 * Attribution is observed on every cut, then retained from lifecycle creation
 * by [EffectTracker] until that fingerprint is destroyed.
 */
@ConsistentCopyVisibility
data class EffectProjectionFacts private constructor(
    val boostEntries: List<BoostEntry>,
    val keywordEntries: List<KeywordEntry>,
    val grantedAbilityEntries: List<GrantedAbilityEntry>,
    val crewStates: List<CrewState>,
    val saddleStates: List<SaddleState>,
    val reconfigureStates: List<ReconfigureState>,
    val pendingEarthbendResolutions: List<PendingEarthbendResolution>,
    val battlefieldEarthbendSignatures: List<BattlefieldEarthbendSignature>,
    val ptStatics: List<EffectTracker.PtStatic>,
    val sourcedLayers: List<SourcedContinuousLayer>,
    val legacyControlObservations: List<LegacyControlObservation>,
) {
    internal fun withoutPendingEarthbendResolutions(): EffectProjectionFacts =
        copy(grantedAbilityEntries = emptyList(), pendingEarthbendResolutions = emptyList())

    internal fun withGrantedAbilityEntries(entries: List<GrantedAbilityEntry>): EffectProjectionFacts =
        copy(grantedAbilityEntries = java.util.Collections.unmodifiableList(entries.toList()))

    internal fun withLegacyControlObservations(entries: List<LegacyControlObservation>): EffectProjectionFacts =
        if (entries.isEmpty()) this else copy(legacyControlObservations = java.util.Collections.unmodifiableList(entries.toList()))

    companion object {
        operator fun invoke(
            boostEntries: List<BoostEntry> = emptyList(),
            keywordEntries: List<KeywordEntry> = emptyList(),
            grantedAbilityEntries: List<GrantedAbilityEntry> = emptyList(),
            crewStates: List<CrewState> = emptyList(),
            saddleStates: List<SaddleState> = emptyList(),
            reconfigureStates: List<ReconfigureState> = emptyList(),
            pendingEarthbendResolutions: List<PendingEarthbendResolution> = emptyList(),
            battlefieldEarthbendSignatures: List<BattlefieldEarthbendSignature> = emptyList(),
            ptStatics: List<EffectTracker.PtStatic> = emptyList(),
            sourcedLayers: List<SourcedContinuousLayer> = emptyList(),
        ): EffectProjectionFacts =
            EffectProjectionFacts(
                unmodifiable(boostEntries),
                unmodifiable(keywordEntries),
                unmodifiable(grantedAbilityEntries),
                unmodifiable(crewStates),
                unmodifiable(saddleStates),
                unmodifiable(reconfigureStates),
                unmodifiable(pendingEarthbendResolutions),
                unmodifiable(battlefieldEarthbendSignatures),
                unmodifiable(ptStatics),
                unmodifiable(sourcedLayers),
                emptyList(),
            )

        private fun <T> unmodifiable(values: List<T>): List<T> = java.util.Collections.unmodifiableList(values.toList())
    }

    data class LegacyControlObservation(
        val source: ForgeCardId,
        val target: ForgeCardId,
        val timestamp: Long,
        val targetIncarnation: Long,
        val initialController: SeatId? = null,
    )

    data class BoostEntry(
        val forgeCardId: ForgeCardId,
        val timestamp: Long,
        val staticId: Long,
        val power: Int,
        val toughness: Int,
        val sourceAbilityGrpId: Int? = null,
        val sourceForgeCardId: ForgeCardId? = null,
    )

    data class KeywordEntry(
        val forgeCardId: ForgeCardId,
        val timestamp: Long,
        val staticId: Long,
        val keyword: String,
        val affectorForgeCardId: ForgeCardId? = null,
        val abilityGrpId: Int? = null,
        /** The keyword counter type granting this keyword, or 0 when an effect grants it. */
        val counterType: Int = 0,
        val dynamic: DynamicKeyword? = null,
    )

    /** One ability currently supplied by an effect. */
    data class GrantedAbilityEntry(
        val forgeCardId: ForgeCardId,
        val timestamp: Long,
        val staticId: Long,
        val abilityGrpId: Int,
        val uniqueAbilityId: Int,
        val sourceForgeCardId: ForgeCardId? = null,
        /** The card a copied ability belongs to, when that is not the source of the grant. */
        val originalForgeCardId: ForgeCardId? = null,
        val isMana: Boolean = false,
    )

    @ConsistentCopyVisibility
    data class CrewState private constructor(
        val vehicleForgeCardId: ForgeCardId,
        val crewSourceForgeCardIds: List<ForgeCardId>,
        val isCreature: Boolean,
        val crewAbilityGrpId: Int?,
    ) {
        companion object {
            operator fun invoke(
                vehicleForgeCardId: ForgeCardId,
                crewSourceForgeCardIds: List<ForgeCardId>,
                isCreature: Boolean,
                crewAbilityGrpId: Int?,
            ): CrewState =
                CrewState(
                    vehicleForgeCardId,
                    java.util.Collections.unmodifiableList(crewSourceForgeCardIds.toList()),
                    isCreature,
                    crewAbilityGrpId,
                )
        }
    }

    @ConsistentCopyVisibility
    data class SaddleState private constructor(
        val mountForgeCardId: ForgeCardId,
        val saddleSourceForgeCardIds: List<ForgeCardId>,
    ) {
        companion object {
            operator fun invoke(
                mountForgeCardId: ForgeCardId,
                saddleSourceForgeCardIds: List<ForgeCardId>,
            ): SaddleState =
                SaddleState(
                    mountForgeCardId,
                    java.util.Collections.unmodifiableList(saddleSourceForgeCardIds.toList()),
                )
        }
    }

    data class ReconfigureState(
        val forgeCardId: ForgeCardId,
        val isAttached: Boolean,
        val isCreature: Boolean,
        val attachAbilityGrpId: Int?,
    )

    @ConsistentCopyVisibility
    data class PendingEarthbendResolution private constructor(
        val version: Long,
        val sourceCardId: ForgeCardId,
        val sourceAbilityGrpId: Int,
        val abilityForgeId: Int,
        val targetCardIds: List<ForgeCardId>,
    ) {
        companion object {
            operator fun invoke(
                version: Long,
                sourceCardId: ForgeCardId,
                sourceAbilityGrpId: Int,
                abilityForgeId: Int,
                targetCardIds: List<ForgeCardId>,
            ): PendingEarthbendResolution =
                PendingEarthbendResolution(
                    version,
                    sourceCardId,
                    sourceAbilityGrpId,
                    abilityForgeId,
                    java.util.Collections.unmodifiableList(targetCardIds.toList()),
                )
        }
    }

    data class BattlefieldEarthbendSignature(
        val forgeCardId: ForgeCardId,
        val signature: EarthbendTracker.Signature,
    )

    init {
        require(pendingEarthbendResolutions.map { it.version }.distinct().size == pendingEarthbendResolutions.size) {
            "Earthbend resolution versions must be unique within one cut"
        }
    }
}

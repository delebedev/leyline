package leyline.game.mapping

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.ProjectionKey
import leyline.bridge.types.SeatId
import leyline.game.snapshot.BoundCard
import leyline.game.snapshot.StackEntry
import java.util.Collections

/** Immutable, viewer-specific projection work appended to one state frame. */
class ViewerProjectionIntent private constructor(
    supplements: List<ProjectionSupplement>,
    val privateCardPrompt: PrivateCardPromptProjection?,
    val orderPrompt: OrderPromptProjection?,
) {
    val supplements: List<ProjectionSupplement> = supplements.frozenCopy()

    override fun equals(other: Any?): Boolean =
        this === other ||
            other is ViewerProjectionIntent &&
            supplements == other.supplements &&
            privateCardPrompt == other.privateCardPrompt &&
            orderPrompt == other.orderPrompt

    override fun hashCode(): Int =
        31 * (31 * supplements.hashCode() + (privateCardPrompt?.hashCode() ?: 0)) + (orderPrompt?.hashCode() ?: 0)

    companion object {
        val EMPTY = ViewerProjectionIntent(emptyList(), null, null)

        fun of(
            supplements: List<ProjectionSupplement> = emptyList(),
            privateCardPrompt: PrivateCardPromptProjection? = null,
            orderPrompt: OrderPromptProjection? = null,
        ): ViewerProjectionIntent = ViewerProjectionIntent(supplements, privateCardPrompt, orderPrompt)
    }
}

/**
 * What one prompt needs before its request can name cards. [sourceKey] reserves an instance id for the prompt's source
 * even when no zone holds it yet, such as a copy choosing as it enters; no object is sent for it.
 * [candidateForgeIds] lists only the cards to expose privately to the viewer, and is empty for a prompt that needs just
 * the source id.
 */
class PrivateCardPromptProjection private constructor(
    candidateForgeIds: List<ForgeCardId>,
    val sourceKey: ProjectionKey?,
) {
    val candidateForgeIds: List<ForgeCardId> = candidateForgeIds.frozenCopy()

    override fun equals(other: Any?): Boolean =
        this === other ||
            other is PrivateCardPromptProjection &&
            candidateForgeIds == other.candidateForgeIds &&
            sourceKey == other.sourceKey

    override fun hashCode(): Int = 31 * candidateForgeIds.hashCode() + (sourceKey?.hashCode() ?: 0)

    companion object {
        fun of(
            candidateForgeIds: List<ForgeCardId>,
            sourceKey: ProjectionKey?,
        ): PrivateCardPromptProjection = PrivateCardPromptProjection(candidateForgeIds, sourceKey)
    }
}

/** Ordered annotations and identity reservations that supplement the mapped frame. */
sealed interface ProjectionSupplement {
    data class LibraryArrangementStarted(
        val seat: SeatId,
        val kind: leyline.game.annotations.LibraryArrangementKind,
    ) : ProjectionSupplement

    /** The executing stack item starts resolution before its blocking effect choice. */
    data class ResolutionStarted(
        val entry: StackEntry,
    ) : ProjectionSupplement

    /** Selected alternative cost visible on the announced stack spell before target submission. */
    data class SelectedCastOption(
        val sourceForgeId: ForgeCardId,
        val alternateCostGrpId: Int,
        val castAbilityGrpId: Int = alternateCostGrpId,
    ) : ProjectionSupplement

    data object PhaseTransition : ProjectionSupplement

    data class PlayerSelectingTargets(
        val sourceForgeId: ForgeCardId,
        val seatId: SeatId,
        val stackAbilityForgeId: Int? = null,
    ) : ProjectionSupplement

    /** Keeps a stack ability of the previous snapshot listed while Forge's stack does not hold it. */
    data class ReserveTriggeredAbility(
        val forgeAbilityId: Int,
    ) : ProjectionSupplement

    /** Ability visible before Forge admits it to the stack and retained in the next diff baseline. */
    data class PreStackAbility(
        val forgeAbilityId: Int,
        val sourceForgeCardId: ForgeCardId,
        val abilityGrpId: Int,
        val sourceCardGrpId: Int,
        val ownerSeatId: SeatId,
        val controllerSeatId: SeatId,
        val targetForgeCardIds: List<ForgeCardId>,
        val isActivatedAbility: Boolean = true,
        /**
         * Keep the ability listed in later states until Forge admits or abandons it, as a
         * submitted target does; set by an activation's mode request.
         */
        val holdUntilAdmitted: Boolean = false,
    ) : ProjectionSupplement

    /** Copied spell visible on the client stack while Forge is choosing its new targets. */
    data class PreStackSpell(
        val card: BoundCard,
    ) : ProjectionSupplement

    data class SubmitPendingTargets(
        val spellInstanceId: InstanceId,
        val seatId: SeatId,
        val version: Long,
    ) : ProjectionSupplement

    data class StaticParityChoice(
        val sourceForgeId: ForgeCardId,
        val evenForgeIds: List<ForgeCardId>,
        val oddForgeIds: List<ForgeCardId>,
    ) : ProjectionSupplement
}

/** Candidate exposure and optional synthetic state used by one Order prompt. */
class OrderPromptProjection private constructor(
    candidateForgeIds: List<ForgeCardId>,
    val sourceForgeId: ForgeCardId?,
    val move: OrderZoneMoveFact?,
) {
    val candidateForgeIds: List<ForgeCardId> = candidateForgeIds.frozenCopy()

    override fun equals(other: Any?): Boolean =
        this === other ||
            other is OrderPromptProjection &&
            candidateForgeIds == other.candidateForgeIds &&
            sourceForgeId == other.sourceForgeId &&
            move == other.move

    override fun hashCode(): Int = 31 * (31 * candidateForgeIds.hashCode() + (sourceForgeId?.hashCode() ?: 0)) + (move?.hashCode() ?: 0)

    companion object {
        fun of(
            candidateForgeIds: List<ForgeCardId>,
            sourceForgeId: ForgeCardId? = null,
            move: OrderZoneMoveFact? = null,
        ): OrderPromptProjection = OrderPromptProjection(candidateForgeIds, sourceForgeId, move)
    }
}

/** Shell observation for a synthetic hand-to-library move owned by one Order window. */
class OrderZoneMoveFact private constructor(
    val seatId: SeatId,
    forgeCardIds: List<ForgeCardId>,
    val putOnTop: Boolean,
) {
    val forgeCardIds: List<ForgeCardId> = forgeCardIds.frozenCopy()

    override fun equals(other: Any?): Boolean =
        this === other ||
            other is OrderZoneMoveFact &&
            seatId == other.seatId &&
            forgeCardIds == other.forgeCardIds &&
            putOnTop == other.putOnTop

    override fun hashCode(): Int = 31 * (31 * seatId.hashCode() + forgeCardIds.hashCode()) + putOnTop.hashCode()

    companion object {
        fun of(
            seatId: SeatId,
            forgeCardIds: List<ForgeCardId>,
            putOnTop: Boolean,
        ): OrderZoneMoveFact = OrderZoneMoveFact(seatId, forgeCardIds, putOnTop)
    }
}

private fun <T> List<T>.frozenCopy(): List<T> = Collections.unmodifiableList(ArrayList(this))

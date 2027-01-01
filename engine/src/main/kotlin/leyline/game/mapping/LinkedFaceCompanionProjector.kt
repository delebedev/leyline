package leyline.game.mapping

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.game.annotations.TransferResult
import leyline.game.snapshot.BoundCard
import leyline.game.snapshot.GsmSnapshot
import leyline.game.snapshot.LinkedFaceRole
import leyline.game.state.ProjectionState
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.Visibility

/** Projects supported secondary-face companions without adding them to zone membership. */
object LinkedFaceCompanionProjector {
    fun append(
        transferResult: TransferResult,
        snap: GsmSnapshot,
        editor: ProjectionState.Editor,
        environment: StateProjectionEnvironment,
        frameIds: FrameIdResolver,
        prev: GsmSnapshot?,
        revealedHandSeat: Int? = null,
        privateViewer: Int? = null,
    ): TransferResult {
        val parents = transferResult.patchedObjects.toMutableList()
        val transientHiddenFamilyIds = mutableSetOf<Int>()
        val companions =
            snap.boundCards.values.filter { it.linkedFaces.isNotEmpty() }.flatMap { bound ->
                val parentIid = frameIds.cardIid(bound.forgeCardId)
                val parent =
                    parents.firstOrNull { obj ->
                        obj.instanceId == parentIid.value &&
                            (obj.type == GameObjectType.Card || obj.type == GameObjectType.Token)
                    }
                        ?: buildTransferredParent(
                            bound,
                            parentIid.value,
                            transferResult,
                            environment,
                            snap,
                            prev,
                            revealedHandSeat,
                            privateViewer,
                        )?.also { transferredParent ->
                            parents.add(transferredParent)
                            transientHiddenFamilyIds.add(transferredParent.instanceId)
                        }
                        ?: return@flatMap emptyList()
                val faces =
                    bound.linkedFaces.map { face ->
                        face.copy(grpId = selectedStackFaceGrpId(parentIid.value, face.role, transferResult) ?: face.grpId)
                    }
                companions(faces, parent, editor, environment).onEach { companion ->
                    if (parent.instanceId in transientHiddenFamilyIds) transientHiddenFamilyIds.add(companion.instanceId)
                }
            }
        return transferResult.copy(
            patchedObjects = parents + companions,
            transientTransferObjectIds = transferResult.transientTransferObjectIds + transientHiddenFamilyIds,
        )
    }

    internal fun companions(
        faces: List<leyline.game.snapshot.LinkedFaceDescriptor>,
        parent: wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo,
        editor: ProjectionState.Editor,
        environment: StateProjectionEnvironment,
    ) = faces.map { face ->
        val companionIid =
            editor.identities
                .getOrAlloc(
                    FrameIdResolver.linkedFaceCompanionForgeId(InstanceId(parent.instanceId), face.role),
                ).value
        ObjectMapper.buildLinkedFaceObject(face, companionIid, parent, environment.cardProto)
    }

    private fun selectedStackFaceGrpId(
        parentIid: Int,
        role: LinkedFaceRole,
        transferResult: TransferResult,
    ): Int? =
        transferResult.transfers
            .firstOrNull { transfer ->
                transfer.newId == parentIid &&
                    when (role) {
                        LinkedFaceRole.Adventure -> transfer.isAdventureCast
                        LinkedFaceRole.Omen -> transfer.isOmenCast
                    }
            }?.grpId

    @Suppress("LongParameterList")
    private fun buildTransferredParent(
        bound: BoundCard,
        parentIid: Int,
        transferResult: TransferResult,
        environment: StateProjectionEnvironment,
        snap: GsmSnapshot,
        prev: GsmSnapshot?,
        revealedHandSeat: Int?,
        privateViewer: Int?,
    ) = transferResult.transfers
        .firstOrNull { transfer -> transfer.forgeCardId == bound.forgeCardId && transfer.newId == parentIid }
        // A permitted library look already supplied the visible parent through ZoneMapper.
        ?.takeUnless { it.randomizedReturn }
        ?.let { transfer ->
            val parent =
                ObjectMapper.buildFromSnapshot(
                    cardSnap = bound.snapshot,
                    instanceId = parentIid,
                    zoneId = transfer.destZoneId,
                    ownerSeatId = transfer.ownerSeatId,
                    cardProto = environment.cardProto,
                    visibility = Visibility.Public,
                    parentLinkage = bound.parentLinkage,
                )
            // A card that leaves or enters a hidden zone shows its identity only to the seats that may see it there.
            // Face-down exile counts only as a source: a card entering it is projected with the shared zones.
            val owner = bound.snapshot.owner
            val sourceViewers =
                hiddenZoneViewers(transfer.srcZoneId, owner, snap, revealedHandSeat, privateViewer)
                    ?: prev
                        ?.objects
                        ?.get(bound.forgeCardId)
                        ?.takeIf { transfer.srcZoneId == ZoneIds.EXILE && it.isFaceDownInExile }
                        ?.mayLookSeatIds
                        ?.mapTo(mutableSetOf()) { it.value }
            val viewers = listOfNotNull(sourceViewers, hiddenZoneViewers(transfer.destZoneId, owner, snap, revealedHandSeat, privateViewer))
            if (viewers.isEmpty()) parent else parent.privateTo(viewers.flatten().toSet())
        }

    /** Seats that may see a card in the owner's hand, library or sideboard [zoneId]; null for any other zone. */
    private fun hiddenZoneViewers(
        zoneId: Int,
        owner: SeatId,
        snap: GsmSnapshot,
        revealedHandSeat: Int?,
        privateViewer: Int?,
    ): Set<Int>? =
        when (zoneId) {
            ZoneIds.handOf(
                owner,
            ),
            -> ZoneMapper.handZoneViewers(owner, snap, revealHand = revealedHandSeat == owner.value, privateViewer = privateViewer)
            ZoneIds.libraryOf(owner), ZoneIds.sideboardOf(owner) -> setOf(owner.value)
            else -> null
        }

    private fun GameObjectInfo.privateTo(viewers: Set<Int>): GameObjectInfo =
        toBuilder().setVisibility(Visibility.Private).addAllViewers(viewers.sorted()).build()

    /** Reconstruct companion ids projected for a prior snapshot and viewer. */
    fun instanceIds(
        snap: GsmSnapshot,
        editor: ProjectionState.Editor,
        viewingSeatId: Int,
        parentIidLookup: ((ForgeCardId) -> InstanceId?)? = null,
    ): Set<Int> =
        snap.boundCards.values
            .asSequence()
            .filter { bound ->
                val zoneId =
                    snap.zones.values
                        .firstOrNull { bound.forgeCardId in it.contents }
                        ?.id
                when (zoneId) {
                    in ZoneIds.libraries -> false
                    in ZoneIds.hands ->
                        viewingSeatId == 0 || viewingSeatId in ZoneMapper.handZoneViewers(bound.snapshot.owner, snap, revealHand = false)
                    in ZoneIds.sideboards ->
                        viewingSeatId == 0 || viewingSeatId == bound.snapshot.owner.value
                    else -> true
                }
            }.flatMap { bound ->
                val parentIid = parentIidLookup?.invoke(bound.forgeCardId) ?: editor.identities.getOrAlloc(bound.forgeCardId)
                val zoneId =
                    snap.zones.values
                        .firstOrNull { bound.forgeCardId in it.contents }
                        ?.id
                bound.linkedFaces.asSequence().mapNotNull { face ->
                    val surrogate = FrameIdResolver.linkedFaceCompanionForgeId(parentIid, face.role)
                    if (zoneId in ZoneIds.libraries) {
                        editor.identities.peek(surrogate)?.value
                    } else {
                        editor.identities.getOrAlloc(surrogate).value
                    }
                }
            }.toSet()

    fun isCompanionType(type: GameObjectType): Boolean = type in companionTypes

    private val companionTypes =
        leyline.game.snapshot.LinkedFaceRole.entries
            .mapTo(mutableSetOf()) { it.objectType }
}

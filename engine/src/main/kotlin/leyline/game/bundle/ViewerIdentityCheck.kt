package leyline.game.bundle

import com.google.protobuf.Descriptors.FieldDescriptor.JavaType
import com.google.protobuf.Message
import leyline.game.codes.DetailKeys
import leyline.game.data.CardRepository
import leyline.game.mapping.ZoneIds
import leyline.game.snapshot.LinkedFaceRole
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.SearchReq
import wotc.mtgo.gre.external.messaging.Messages.Visibility

/**
 * What a seat may know of the libraries at one cut: the instances it may not know, and whether a
 * choice Forge was offering the seat set them ([ViewerIdentityCheck.checkLibraryKnowledge]).
 */
data class LibraryKnowledge(
    val hidden: Set<Int>,
    val choiceOffered: Boolean,
)

/**
 * Checks the messages each seat receives for card identities that seat may not know.
 *
 * - A private object lists the receiving seat among its viewers.
 * - An object shown face-down to a seat that is not its viewer keeps that face-down
 *   identity in the `grpid` of its resolution annotations until the seat receives it face up.
 * - A card identity in another seat's library, hand or sideboard needs one of: the zone lists
 *   the receiving seat as a viewer (a revealed hand); the object's own viewers list the seat
 *   and the zone's owner (a granted look); or a request to the seat names the object, the latest
 *   one before the GSM or the next one after it. A request settles what it leaves unexplained, and
 *   so does the end of the batch. A SearchReq can also explain an Adventure
 *   within the batch when its parent Card in the same GSM is one of the searched items and
 *   the catalog confirms the exact Adventure face.
 */
internal class ViewerIdentityCheck(
    private val cardRepository: CardRepository?,
) {
    /** Each Adventure observation has its own same-GSM evidence of parent linkage. */
    private data class Observation(
        val instanceId: Int,
        val adventureGsId: Int?,
    )

    private data class SearchParent(
        val instanceId: Int,
        val zoneId: Int,
    )

    private class Unexplained(
        val gsId: Int,
        val message: String,
        val searchParent: SearchParent?,
    )

    private class SeatState {
        /** Instance id to the face-down grpId the seat was last shown. */
        val concealed = mutableMapOf<Int, Int>()

        /** Zone id to the viewers it was last delivered with. */
        val zoneViewers = mutableMapOf<Int, List<Int>>()
        val zoneMembers = mutableMapOf<Int, List<Int>>()

        /** Card ids the seat's latest request offers; a new request replaces them and settles what it leaves unexplained. */
        val named = mutableSetOf<Int>()
        var search: SearchReq? = null
        val unexplained = linkedMapOf<Observation, Unexplained>()
    }

    private val seats = mutableMapOf<Int, SeatState>()

    /** Records the baseline [gsm] delivered to [seatIds]; reports nothing. */
    fun seed(
        gsm: GameStateMessage,
        seatIds: List<Int>,
    ) {
        seatIds.forEach { seat -> absorb(seats.getOrPut(seat, ::SeatState), gsm, seat) }
    }

    fun check(
        msg: GREToClientMessage,
        report: (Int, String) -> Unit,
    ) {
        msg.systemSeatIdsList.forEach { seat -> check(msg, seat, report) }
    }

    /**
     * Checks a single library window with independent, per-seat disclosure evidence.
     * The caller supplies the instances still hidden after applying that window's look and
     * chooser grants. The request and its claimed viewers cannot grant access here.
     */
    fun checkLibraryDisclosure(
        msg: GREToClientMessage,
        seat: Int,
        hiddenLibraryIds: Set<Int>,
        report: (Int, String) -> Unit,
    ) {
        if (msg.hasGameStateMessage()) {
            val gsm = msg.gameStateMessage
            for (obj in gsm.gameObjectsList) {
                val libraryId = obj.parentId.takeIf { it in hiddenLibraryIds } ?: obj.instanceId
                if (libraryId in hiddenLibraryIds && obj.grpId != 0) {
                    report(gsm.gameStateId, "seat $seat received grpId ${obj.grpId} for hidden library object $libraryId")
                }
            }
            for (annotation in gsm.annotationsList + gsm.persistentAnnotationsList) {
                val id = annotation.affectorId
                if (id !in hiddenLibraryIds) continue
                val grpId = identityGrpId(annotation) ?: continue
                if (grpId != 0) {
                    report(gsm.gameStateId, "seat $seat received grpid $grpId in ${annotation.typeList} for hidden library object $id")
                }
            }
        } else if (msg.type in PROMPT_GRE_TYPES) {
            val candidates = mutableSetOf<Int>()
            collectCandidateIds(msg, candidates)
            for (id in candidates intersect hiddenLibraryIds) {
                report(msg.gameStateId, "seat $seat received hidden library candidate $id in ${msg.type}")
            }
        }
    }

    /**
     * Checks one delivered batch against what [seat] may know of the libraries at each cut.
     * [knowledgeFor] gives it per message, or null when none was recorded.
     *
     * While Forge offers the seat a choice, what Forge lets it see for that choice (the options and
     * any delayed reveal, which for a library search is the searchable library) is all the batch
     * may show of any library, in states and in request candidates alike.
     *
     * Otherwise only the seat's own library is checked, in states: a card a request in the batch
     * offers is known through that request, and a search of the seat's own library lets it see the
     * whole library (CR 701.23a), so a batch carrying one is not checked.
     */
    fun checkLibraryKnowledge(
        messages: List<GREToClientMessage>,
        seat: Int,
        knowledgeFor: (GREToClientMessage) -> LibraryKnowledge?,
        report: (Int, String) -> Unit,
    ) {
        val ownLibrary = ZoneIds.libraryOf(seat)
        val ownSearch =
            messages.any {
                ownLibrary in it.searchReq.zonesToSearchList ||
                    ownLibrary in it.searchFromGroupsReq.zonesToSearchList
            }
        val offered = mutableSetOf<Int>()
        messages.filter { it.type in PROMPT_GRE_TYPES }.forEach { collectCandidateIds(it, offered) }
        for (msg in messages) {
            val knowledge = knowledgeFor(msg) ?: continue
            when {
                knowledge.choiceOffered -> checkLibraryDisclosure(msg, seat, knowledge.hidden, report)
                !ownSearch && msg.hasGameStateMessage() -> checkLibraryDisclosure(msg, seat, knowledge.hidden - offered, report)
            }
        }
    }

    /** A message addressed to several seats reaches each of them. */
    private fun check(
        msg: GREToClientMessage,
        seat: Int,
        report: (Int, String) -> Unit,
    ) {
        val state = seats.getOrPut(seat, ::SeatState)
        if (!msg.hasGameStateMessage()) {
            // A notice sent to both seats, such as the starting-player prompt, is no seat's own request.
            if (msg.type in PROMPT_GRE_TYPES && msg.systemSeatIdsCount == 1) {
                state.named.clear()
                collectCandidateIds(msg, state.named)
                state.search = msg.searchReq.takeIf { msg.type == GREMessageType.SearchReq_695e && msg.hasSearchReq() }
                state.unexplained.entries.removeAll { (observation, unexplained) ->
                    observation.instanceId in state.named || state.search.discloses(unexplained.searchParent)
                }
                flush(state, report)
            }
            return
        }
        val gsm = msg.gameStateMessage
        absorb(state, gsm, seat)
        for (obj in gsm.gameObjectsList) {
            if (obj.visibility == Visibility.Private && seat !in obj.viewersList) {
                report(
                    gsm.gameStateId,
                    "seat $seat received private object ${obj.instanceId} (grpId ${obj.grpId}) for viewers ${obj.viewersList}",
                )
            }
            if (revealsHiddenCard(state, obj, seat)) {
                val parent = searchParent(state, gsm, obj, seat)
                if (state.search.discloses(parent)) continue
                val observation = Observation(obj.instanceId, gsm.gameStateId.takeIf { obj.type == GameObjectType.Adventure_a4aa })
                state.unexplained[observation] =
                    Unexplained(
                        gsm.gameStateId,
                        "seat $seat received grpId ${obj.grpId} for object ${obj.instanceId} in hidden zone ${obj.zoneId} " +
                            "of seat ${HIDDEN_ZONE_OWNERS[obj.zoneId]} that no request to it names",
                        parent,
                    )
            }
        }
        for (annotation in gsm.annotationsList + gsm.persistentAnnotationsList) {
            val shown = identityGrpId(annotation) ?: continue
            val faceDown = state.concealed[annotation.affectorId] ?: continue
            if (shown != 0 && shown != faceDown) {
                report(
                    gsm.gameStateId,
                    "seat $seat received grpid $shown in ${annotation.typeList} for face-down object ${annotation.affectorId} " +
                        "shown as $faceDown",
                )
            }
        }
    }

    /** Reports identities that no request explained by the end of their batch. */
    fun endBatch(report: (Int, String) -> Unit) {
        seats.values.forEach {
            flush(it, report)
            it.search = null
        }
    }

    private fun flush(
        state: SeatState,
        report: (Int, String) -> Unit,
    ) {
        state.unexplained.values.forEach { report(it.gsId, it.message) }
        state.unexplained.clear()
    }

    private fun absorb(
        state: SeatState,
        gsm: GameStateMessage,
        seat: Int,
    ) {
        gsm.diffDeletedInstanceIdsList.forEach(state.concealed::remove)
        if (gsm.type == GameStateType.Full) state.zoneMembers.clear()
        gsm.zonesList.forEach {
            state.zoneViewers[it.zoneId] = it.viewersList
            state.zoneMembers[it.zoneId] = it.objectInstanceIdsList
        }
        for (obj in gsm.gameObjectsList) {
            if (obj.isFacedown && seat !in obj.viewersList) {
                state.concealed[obj.instanceId] = obj.grpId
            } else {
                state.concealed.remove(obj.instanceId)
            }
        }
    }

    /**
     * A card identity in another seat's hidden zone that nothing explains yet. A look granted by
     * Forge lists the zone's owner with every seat that may look; a prompt candidate projected
     * for one viewer lists that viewer alone and needs the seat's latest request to name it.
     */
    private fun revealsHiddenCard(
        state: SeatState,
        obj: GameObjectInfo,
        seat: Int,
    ): Boolean {
        val owner = HIDDEN_ZONE_OWNERS[obj.zoneId] ?: return false
        if (owner == seat || seat in state.zoneViewers[obj.zoneId].orEmpty()) return false
        if (seat in obj.viewersList && owner in obj.viewersList) return false
        return obj.type != GameObjectType.RevealedCard && obj.grpId != 0 && obj.instanceId !in state.named
    }

    /** A visible Card and its unlisted Adventure share the search disclosure for the Card. */
    private fun searchParent(
        state: SeatState,
        gsm: GameStateMessage,
        obj: GameObjectInfo,
        seat: Int,
    ): SearchParent? {
        if (obj.type != GameObjectType.Adventure_a4aa || obj.parentId == 0) return null
        if (obj.visibility != Visibility.Private || seat !in obj.viewersList || obj.isFacedown) return null
        val parent = gsm.gameObjectsList.singleOrNull { it.instanceId == obj.parentId } ?: return null
        if (parent.type != GameObjectType.Card || parent.grpId == 0 || parent.isFacedown) return null
        val sharesVisibility =
            parent.zoneId == obj.zoneId &&
                parent.visibility == obj.visibility &&
                parent.viewersList.toSet() == obj.viewersList.toSet()
        val sharesControl = parent.ownerSeatId == obj.ownerSeatId && parent.controllerSeatId == obj.controllerSeatId
        if (!sharesVisibility || !sharesControl) return null
        val parentListed = parent.instanceId in state.zoneMembers[parent.zoneId].orEmpty()
        val companionListed = state.zoneMembers.values.any { obj.instanceId in it }
        if (!parentListed || companionListed || adventureFaceGrpId(parent.grpId) != obj.grpId) return null
        return SearchParent(parent.instanceId, parent.zoneId)
    }

    private fun adventureFaceGrpId(parentGrpId: Int): Int? {
        val repo = cardRepository ?: return null
        val role = LinkedFaceRole.Adventure
        val parent = repo.findByGrpId(parentGrpId) ?: return null
        if (parent.grpId != parentGrpId || parent.linkedFaceType != role.parentLinkedType) return null

        var faceGrpId: Int? = null
        for (linkedId in parent.linkedFaceGrpIds) {
            val face = repo.findByGrpId(linkedId) ?: return null
            if (linkedId <= 0 || face.grpId != linkedId) return null
            if (face.linkedFaceType != role.faceLinkedType) continue
            if (faceGrpId != null) return null
            faceGrpId = linkedId
        }
        return faceGrpId
    }

    private fun SearchReq?.discloses(parent: SearchParent?): Boolean =
        this != null && parent != null && parent.instanceId in itemsToSearchList && parent.zoneId in zonesToSearchList

    private fun identityGrpId(annotation: AnnotationInfo): Int? {
        if (annotation.typeList.none { it in IDENTITY_ANNOTATIONS }) return null
        return annotation.detailsList
            .firstOrNull { it.key == DetailKeys.GRPID }
            ?.valueInt32List
            ?.singleOrNull()
    }

    /** Collects the object ids a request offers as candidates or targets. */
    private fun collectCandidateIds(
        message: Message,
        into: MutableSet<Int>,
    ) {
        for ((field, value) in message.allFields) {
            val values = if (field.isRepeated) value as List<*> else listOf(value)
            when {
                field.javaType == JavaType.MESSAGE -> values.forEach { collectCandidateIds(it as Message, into) }
                field.javaType == JavaType.INT && field.name in CANDIDATE_FIELDS -> values.forEach { into += it as Int }
            }
        }
    }

    private companion object {
        /** Request fields that carry offered object ids (groups, selections, searches, orders, targets, actions). */
        val CANDIDATE_FIELDS =
            setOf("instanceId", "instanceIds", "ids", "unfilteredIds", "itemsToSearch", "itemsSought", "targetInstanceId", "targetIds")

        /** Annotations whose `grpid` names the card itself rather than an ability. */
        val IDENTITY_ANNOTATIONS = setOf(AnnotationType.ResolutionStart, AnnotationType.ResolutionComplete)

        /** Library, hand and sideboard zone ids, to their owning seat. */
        val HIDDEN_ZONE_OWNERS =
            listOf(1, 2)
                .flatMap { seat -> listOf(ZoneIds.libraryOf(seat), ZoneIds.handOf(seat), ZoneIds.sideboardOf(seat)).map { it to seat } }
                .toMap()
    }
}

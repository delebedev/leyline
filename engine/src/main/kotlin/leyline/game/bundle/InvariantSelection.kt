package leyline.game.bundle

/** Named checks understood by [InvariantChecker]. Every check is on by default. */
enum class InvariantCheck(
    val id: String,
) {
    MsgIdUnique("msgid_unique"),
    HiFiPending("hifi_pending"),
    InactiveExecution("inactive_execution"),
    GsIdMonotonicity("gsid_monotonicity"),
    GsIdUnique("gsid_unique"),
    GsIdNoSelfRef("gsid_self_ref"),

    /** A state names the last state this recipient received; an opening or rejoin `Full` names none. */
    PrevStateReceived("prev_state_received"),
    AnnotationOrdering("annotation_ordering"),
    PhaseFirst("phase_first"),
    PhaseStepOnce("phase_step_once"),
    NextStep("next_step"),
    TriggeringObjectZone("triggering_object_zone"),
    ResolutionTransferOrdering("resolution_transfer_ordering"),
    ModifiedLifeAffector("modified_life_affector"),
    AidAffector("aid_affector"),
    PersistentPacket("persistent_packet"),
    ZoneTransitionIdentity("zone_transition_identity"),
    ViewerIdentity("viewer_identity"),

    /** A seat receives no identity of a library card it may not know (harness knowledge, see LibraryKnowledgeRecorder). */
    LibraryKnowledge("library_knowledge"),
    AnnotationDetailKeys("annotation_detail_keys"),
    ObjectIdChangedOrigin("object_id_changed_origin"),
    SubmittedTargetsObject("submitted_targets_object"),
    TappedStateAgrees("tapped_state_agrees"),
}

/**
 * Selects which checks are active for a validator run. [protocolFacts], every
 * check, is the default. The narrower selections name the reason a call site
 * runs fewer checks.
 */
class InvariantSelection private constructor(
    private val enabled: Set<InvariantCheck>,
    val relaxationReason: String?,
) {
    fun includes(check: InvariantCheck): Boolean = check in enabled

    internal fun includes(checkId: String): Boolean = enabled.any { it.id == checkId }

    fun isEmpty(): Boolean = enabled.isEmpty()

    companion object {
        private val PROTOCOL_FACTS = InvariantCheck.entries.toSet()

        fun protocolFacts(): InvariantSelection = InvariantSelection(PROTOCOL_FACTS, relaxationReason = null)

        fun protocolFactsExcept(
            because: String,
            vararg checks: InvariantCheck,
        ): InvariantSelection = InvariantSelection(PROTOCOL_FACTS - checks.toSet(), relaxationReason = because)

        fun none(because: String): InvariantSelection = InvariantSelection(emptySet(), relaxationReason = because)

        fun only(
            because: String,
            vararg checks: InvariantCheck,
        ): InvariantSelection = InvariantSelection(checks.toSet(), relaxationReason = because)
    }
}

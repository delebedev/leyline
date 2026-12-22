package leyline.copilot

import forge.StaticData
import forge.card.CardSplitType
import forge.game.Game
import forge.game.combat.Combat
import forge.game.keyword.Keyword
import forge.game.phase.PhaseType
import forge.gamemodes.puzzle.Puzzle
import leyline.bridge.bootstrap.ForgeCatalog
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.config.EngineSettings
import leyline.game.codes.DetailKeys
import leyline.game.data.CardRepository
import leyline.game.data.EvergreenKeywords
import leyline.game.state.GameBridge
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.AttackState
import wotc.mtgo.gre.external.messaging.Messages.BlockState
import wotc.mtgo.gre.external.messaging.Messages.CounterType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.Phase
import wotc.mtgo.gre.external.messaging.Messages.Step
import wotc.mtgo.gre.external.messaging.Messages.SubType
import wotc.mtgo.gre.external.messaging.Messages.SuperType
import wotc.mtgo.gre.external.messaging.Messages.ZoneType
import forge.card.CardType as ForgeCardType
import forge.game.card.CounterType as ForgeCounterType

/**
 * Hydrates a fresh headless Forge game from a serialized [GameStateMessage]
 * so the copilot decision stack can be consulted about a game this process is
 * not hosting.
 *
 * The GSM is projected into Forge's puzzle-format state text, applied via
 * [GameBridge.startPuzzle], and every hydrated card is rebound to the SOURCE
 * game's instanceId through [leyline.game.state.InstanceIdRegistry.bind].
 * After that, [CopilotProposalService.propose] answers the source game's own
 * pending prompt in the source game's id space — no translation layer.
 *
 * Fidelity notes (sorcery-speed consults):
 * - carried: zone contents (battlefield/hand/graveyard/exile), tapped,
 *   summoning sickness, counters, marked damage (lethal damage is approximated:
 *   held one below toughness until state-based actions run), attachments, life totals,
 *   combat assignments, turn number, active player, and phase; stack abilities
 *   of either seat as Forge stack entries ([SnapshotStackImport]); the consult
 *   seat's own in-flight stack cards ride the hand line so target consults can
 *   rebuild their ability
 * - not yet carried: opponent stack cards, triggering objects of stack
 *   abilities, mana pools and delayed triggers
 * - recomputed where possible: dynamic abilities from Forge card scripts;
 *   observable current power/toughness is then reconciled, while effect
 *   provenance and duration remain approximate
 * - libraries ([SnapshotLibrary]): with the consulting seat's deck list, its
 *   library is the deck minus the cards seen elsewhere, in a seeded order; the
 *   opponent's library, and both without a deck list, are filler cards. No consult
 *   family implemented so far depends on library order
 *
 * A lossy snapshot degrades one proposal, never a game: the next consult
 * re-hydrates from the then-current state.
 */
object SnapshotHydration {
    private val log = LoggerFactory.getLogger(SnapshotHydration::class.java)

    private const val FACE_DOWN_CARD_NAME = "Face-down creature"

    /**
     * Hydrate a standalone [GameBridge] from [gsm]. The caller owns the bridge
     * and must call [GameBridge.teardownResources] when done with consults.
     */
    fun hydrate(
        gsm: GameStateMessage,
        consultSeat: Int,
        cardRepository: CardRepository,
        engineSettings: EngineSettings = EngineSettings(),
    ): GameBridge = hydrateWithReport(gsm, consultSeat, cardRepository, engineSettings).bridge

    fun hydrateWithReport(
        gsm: GameStateMessage,
        consultSeat: Int,
        cardRepository: CardRepository,
        engineSettings: EngineSettings = EngineSettings(),
        deckCards: List<Int>? = null,
    ): HydratedSnapshot {
        val projection = project(gsm, consultSeat, cardRepository)
        val library = SnapshotLibrary.project(gsm, consultSeat, deckCards, cardRepository)
        val lines = projection.lines + puzzleLibraryLines(library)
        log.info("Hydrating snapshot from {} state lines", lines.size)
        ForgeCatalog.initializeLocalization()
        val bridge =
            GameBridge(
                engineSettings = engineSettings,
                cardRepository = cardRepository,
            )
        lateinit var puzzle: Puzzle
        try {
            puzzle =
                object : Puzzle(
                    mapOf(
                        "metadata" to
                            listOf(
                                "Name:Snapshot Consult",
                                "Goal:Win",
                                "Turns:99",
                                "Difficulty:Easy",
                                "Description:Hydrated from a serialized game state.",
                            ),
                        "state" to lines,
                    ),
                ) {
                    private var placedReplacements: PlacedReplacementSuppression? = null

                    override fun applyGameOnThread(game: Game) {
                        placedReplacements = PlacedReplacementSuppression.register(game)
                        try {
                            super.applyGameOnThread(game)
                        } finally {
                            placedReplacements?.release()
                        }
                    }

                    override fun beforeStateEffects(game: Game) {
                        placedReplacements?.release()?.let { throw it }
                        importCurrentState(gsm, this, bridge, consultSeat, projection)
                    }
                }
            bridge.startStaticPuzzle(
                puzzle,
                controlledSeat = SeatId(consultSeat),
                beforeRuntimeStart = {},
            )
            return HydratedSnapshot(
                bridge = bridge,
                fidelity = verifyFidelity(gsm, puzzle, projection, bridge).withLibrary(library.features),
            )
        } catch (failure: Throwable) {
            bridge.teardownResources()
            throw failure
        }
    }

    /** Commit every snapshot-derived mutation before Forge settles the imported place once. */
    private fun importCurrentState(
        gsm: GameStateMessage,
        puzzle: Puzzle,
        bridge: GameBridge,
        consultSeat: Int,
        projection: SnapshotProjection,
    ) {
        val game = checkNotNull(bridge.getGame())
        game.triggerHandler.setSuppressAllTriggers(true)
        try {
            rebindInstanceIds(puzzle, bridge)
            SnapshotPlacementCorrections.restoreLifeTotals(gsm, bridge)
            projection.clearedNamedCardIds = SnapshotPlacementCorrections.clearSetupNamedCards(idToCardOf(puzzle))
            SnapshotEnteredThisTurn.restore(gsm, idToCardOf(puzzle), game)
            // Drop grants that only held while every placed card counted as entered this turn.
            game.action.checkStaticAbilities(false)
            reconcileVisibleTypes(gsm, puzzle)
            restoreAttachments(gsm, puzzle, bridge, projection)
            restoreGrantedKeywords(gsm, puzzle)
            // Statics that read combat roles or tap state must apply before power and toughness are reconciled.
            restorePhase(gsm, puzzle, bridge, consultSeat)
            enforceTapState(gsm, puzzle)
            game.action.checkStaticAbilities(false)
            reconcilePowerAndToughness(gsm, puzzle)
            projection.heldDamageById = restoreMarkedDamage(gsm, puzzle)
            projection.stackImport = SnapshotStackImport.import(gsm, bridge, idToCardOf(puzzle))
        } finally {
            game.triggerHandler.setSuppressAllTriggers(false)
        }
    }

    /**
     * Re-assert each battlefield card's tap state from the GSM after puzzle
     * application. Placement replays enters-the-battlefield replacements
     * (e.g. a pay-life-or-enter-tapped land) whose unanswered prompt defaults
     * can tap a card the source game shows untapped — the GSM is the truth.
     */
    private fun enforceTapState(
        gsm: GameStateMessage,
        puzzle: Puzzle,
    ) {
        val tappedByIid = gsm.gameObjectsList.associate { it.instanceId to it.isTapped }
        for ((sourceIid, card) in idToCardOf(puzzle)) {
            val tapped = tappedByIid[sourceIid] ?: continue
            if (card.isInPlay && card.isTapped != tapped) card.isTapped = tapped
        }
    }

    /**
     * Reconcile the disposable advisor's current type and power/toughness to the GSM.
     * Puzzle application already rebuilds printed characteristics, counters,
     * attachments, and static effects. The residual is observable state from
     * effects whose source or duration is not reconstructable from one Full
     * GSM. It is deliberately a current-state boost; the fidelity report keeps
     * dynamic effect semantics classified as approximated.
     */
    private fun reconcileVisibleTypes(
        gsm: GameStateMessage,
        puzzle: Puzzle,
    ) {
        val idToCard = idToCardOf(puzzle)
        for (source in gsm.gameObjectsList) {
            val card = idToCard[source.instanceId] ?: continue
            visibleTypeOf(source)?.let { visibleType ->
                if (!visibleType.matches(card.type)) {
                    card.addChangedCardTypes(
                        visibleType,
                        ForgeCardType(card.type),
                        false,
                        emptySet(),
                        card.game.nextTimestamp,
                        0L,
                        true,
                        false,
                    )
                }
            }
        }
    }

    /**
     * Applies in every projected zone: effects that persist off the battlefield and
     * characteristic-defining abilities counting hidden or in-flight cards can
     * leave a hand or graveyard card's printed values different from the GSM.
     * Off the battlefield the delta is bound to the card's current zone.
     */
    private fun reconcilePowerAndToughness(
        gsm: GameStateMessage,
        puzzle: Puzzle,
    ) {
        val idToCard = idToCardOf(puzzle)
        val battlefieldZoneIds = battlefieldZoneIds(gsm)
        var zoneBound: ZoneBoundPowerToughness? = null
        for (source in gsm.gameObjectsList) {
            val card = idToCard[source.instanceId] ?: continue
            if (!isCreature(source) || card.isInPlay != (source.zoneId in battlefieldZoneIds)) continue
            val powerDelta = if (source.hasPower()) source.power.value - card.netPower else 0
            val toughnessDelta = if (source.hasToughness()) source.toughness.value - card.netToughness else 0
            if (powerDelta == 0 && toughnessDelta == 0) continue
            if (card.isInPlay) {
                card.addPTBoost(powerDelta, toughnessDelta, card.game.nextTimestamp, 0L)
            } else {
                (zoneBound ?: ZoneBoundPowerToughness.register(card.game).also { zoneBound = it })
                    .add(card, powerDelta, toughnessDelta)
            }
        }
    }

    private fun restoreAttachments(
        gsm: GameStateMessage,
        puzzle: Puzzle,
        bridge: GameBridge,
        projection: SnapshotProjection,
    ) {
        val cards = idToCardOf(puzzle)
        val playerSeats = gsm.playersList.mapTo(mutableSetOf()) { it.systemSeatNumber }
        for ((sourceId, targetId) in projection.allAttachmentTargetsByIid) {
            val source = cards[sourceId] ?: continue
            val target =
                if (targetId in projection.projectedIds) {
                    cards[targetId]
                } else {
                    targetId.takeIf { it in playerSeats }?.let { bridge.getPlayer(SeatId(it)) }
                }
            if (target != null && source.entityAttachedTo !== target) {
                if (source.hasKeyword(Keyword.RECONFIGURE)) {
                    // Import the existing relation without replaying Reconfigure's attach-time ability path.
                    source.setEntityAttachedTo(target)
                    target.addAttachedCard(source)
                } else {
                    source.attachToEntity(target, null, true)
                }
            }
        }
    }

    /** Restore recognized temporary survival grants before marked damage is committed. */
    private fun restoreGrantedKeywords(
        gsm: GameStateMessage,
        puzzle: Puzzle,
    ) {
        val cards = idToCardOf(puzzle)
        for (annotation in gsm.persistentAnnotationsList) {
            if (AnnotationType.AddAbility_af5a !in annotation.typeList) continue
            val keywords =
                annotation.detailsList
                    .filter { it.key == DetailKeys.GRPID }
                    .flatMap { it.valueInt32List }
                    .mapNotNull(EvergreenKeywords::fromAbilityId)
            if (keywords.isEmpty()) continue
            for (affectedId in annotation.affectedIdsList) {
                val card = cards[affectedId] ?: continue
                card.addChangedCardKeywords(keywords, null, false, card.game.nextTimestamp, null)
            }
        }
    }

    /** Returns the damage written per instance id, for verification. */
    private fun restoreMarkedDamage(
        gsm: GameStateMessage,
        puzzle: Puzzle,
    ): Map<Int, Int> {
        val cards = idToCardOf(puzzle)
        val written = mutableMapOf<Int, Int>()
        for (source in gsm.gameObjectsList) {
            if (source.damage <= 0) continue
            val card = cards[source.instanceId] ?: continue
            card.damage = heldDamage(source, card)
            written[source.instanceId] = card.damage
        }
        return written
    }

    /**
     * Project [gsm] into Forge puzzle-format state lines. Exposed for tests
     * and fidelity debugging.
     */
    fun toPuzzleLines(
        gsm: GameStateMessage,
        consultSeat: Int,
        cardRepository: CardRepository,
        deckCards: List<Int>? = null,
    ): List<String> =
        project(gsm, consultSeat, cardRepository).lines +
            puzzleLibraryLines(SnapshotLibrary.project(gsm, consultSeat, deckCards, cardRepository))

    /** The library lines as Forge reads them: card names start lower-case, see [optionSafeName]. */
    private fun puzzleLibraryLines(library: SnapshotLibrary.Projection): List<String> = library.lines.map(::optionSafeLibraryLine)

    @Suppress("CyclomaticComplexMethod", "LongMethod") // One projection transaction keeps shared identity sets local.
    private fun project(
        gsm: GameStateMessage,
        consultSeat: Int,
        cardRepository: CardRepository,
    ): SnapshotProjection {
        val zonesById = gsm.zonesList.associateBy { it.zoneId }
        val objects =
            gsm.gameObjectsList.filter {
                it.type == GameObjectType.Card || it.type == GameObjectType.Token
            }

        fun zoneTypeOf(obj: GameObjectInfo): ZoneType? = zonesById[obj.zoneId]?.type

        // Exile is one shared zone; its cards go to their owner's exile.
        fun zoneOwnerOf(obj: GameObjectInfo): Int = zonesById[obj.zoneId]?.ownerSeatId?.takeIf { it > 0 } ?: obj.ownerSeatId

        fun prefix(seat: Int): String = "p${seat - 1}"

        val countersByIid = counterSpecsByInstanceId(gsm)
        val playerSeats = gsm.playersList.mapTo(mutableSetOf()) { it.systemSeatNumber }
        val activeSeat = activeSeatOf(gsm, consultSeat)
        val battlefieldIds =
            objects
                .filter { zoneTypeOf(it) == ZoneType.Battlefield }
                .mapTo(mutableSetOf()) { it.instanceId }
        val allAttachmentTargetsByIid =
            gsm.persistentAnnotationsList
                .filter { AnnotationType.Attachment in it.typeList }
                .mapNotNull { ann ->
                    val source = ann.affectorId.takeIf { it in battlefieldIds } ?: return@mapNotNull null
                    val target = ann.affectedIdsList.singleOrNull() ?: return@mapNotNull null
                    target
                        .takeIf { it in battlefieldIds || it in playerSeats }
                        ?.let { source to it }
                }.toMap()
        val resolvableIds =
            objects
                .filter {
                    it.instanceId in battlefieldIds &&
                        (it.isFacedown || cardRepository.findNameByGrpId(it.grpId) != null)
                }.mapTo(mutableSetOf()) { it.instanceId }
        val attachmentTargetsByIid =
            allAttachmentTargetsByIid.filter { (sourceId, targetId) ->
                sourceId in resolvableIds && (targetId in resolvableIds || targetId in playerSeats)
            }
        val unresolvedIds = mutableSetOf<Int>()
        val projectedIds = mutableSetOf<Int>()

        fun tokenEntry(
            obj: GameObjectInfo,
            name: String,
        ): String {
            if (obj.type == GameObjectType.Token && !obj.isCopy) {
                val script =
                    StaticData
                        .instance()
                        .allTokens.rules.entries
                        .singleOrNull { (_, rules) ->
                            rules.name.removeSuffix(" Token") == name.removeSuffix(" Token") &&
                                visibleTypeOf(obj)?.matches(rules.type) == true
                        }?.key
                if (script != null) return "T:$script"
            }
            val types =
                (obj.superTypesList + obj.cardTypesList + obj.subtypesList)
                    .map { it.name.substringBefore('_') }
                    .filterNot { it.startsWith("None") }
                    .ifEmpty { listOf("Creature") }
            val color =
                obj.colorList
                    .singleOrNull()
                    ?.name
                    ?.substringBefore('_')
            val keywords = if (SubType.Role in obj.subtypesList) "Enchant:Creature" else ""
            return buildString {
                append("t:").append(generatedTokenName(obj, name).replace(',', ' '))
                append(",P:").append(obj.power.value)
                append(",T:").append(obj.toughness.value)
                append(",Cost:0")
                color?.let { append(",Color:").append(it) }
                append(",Types:").append(types.joinToString("-"))
                append(",Keywords:").append(keywords).append(",Image:")
            }
        }

        fun cardEntry(obj: GameObjectInfo): String? {
            if (obj.type == GameObjectType.Token && obj.isCopy && SubType.Room in obj.subtypesList) {
                unresolvedIds += obj.instanceId
                log.warn("Copied Room token iid={} cannot be represented safely", obj.instanceId)
                return null
            }
            val entry =
                if (obj.isFacedown) {
                    tokenEntry(obj, FACE_DOWN_CARD_NAME)
                } else {
                    cardRepository.findNameByGrpId(obj.grpId)?.let { name ->
                        when {
                            obj.type == GameObjectType.Token &&
                                obj.isCopy &&
                                obj.instanceId in battlefieldIds &&
                                isTwoFacedPermanent(
                                    name,
                                ) ->
                                optionSafeName(permanentFaceEntry(name)) + "|IsToken"
                            obj.type == GameObjectType.Token -> tokenEntry(obj, name)
                            obj.instanceId in battlefieldIds && !obj.isCopy -> optionSafeName(permanentFaceEntry(name))
                            else -> optionSafeName(name)
                        }
                    }
                }
            if (entry == null) {
                unresolvedIds += obj.instanceId
                log.warn(
                    "No card name for grpId={} (iid={}), dropping from snapshot",
                    obj.grpId,
                    obj.instanceId,
                )
                return null
            }
            projectedIds += obj.instanceId
            return buildString {
                append(entry)
                append("|Id:").append(obj.instanceId)
                if (obj.isTapped) append("|Tapped")
                if (obj.hasSummoningSickness) append("|SummonSick")
                if (obj.isCombatAttacker(activeSeat)) {
                    append("|Attacking")
                    obj.attackInfo.targetId
                        .takeIf { it in battlefieldIds }
                        ?.let { append(":").append(it) }
                }
                countersByIid[obj.instanceId]?.let { append("|Counters:").append(it.joinToString(",")) }
                // Combat initializes before the late import hook, so resolvable card attachments must exist here too.
                attachmentTargetsByIid[obj.instanceId]
                    ?.takeIf { it in resolvableIds && SubType.Aura in obj.subtypesList }
                    ?.let { append("|AttachedTo:").append(it) }
            }
        }

        fun zoneLine(
            key: String,
            entries: List<String>,
        ): String? = if (entries.isEmpty()) null else "$key=${entries.joinToString(";")}"

        val lines = mutableListOf<String>()

        lines += "ActivePlayer=P${activeSeat - 1}"
        // Cards are placed in a main phase, because placement can invoke mana decisions before Forge
        // initializes combat. restorePhase moves the game to any other step once every card exists.
        lines += "ActivePhase=${hydratedPhaseOf(gsm, activeSeat)?.takeIf { it in MAIN_PHASES } ?: "MAIN1"}"
        lines += "Turn=${gsm.turnInfo.turnNumber.coerceAtLeast(1)}"
        for (player in gsm.playersList) {
            lines += "${prefix(player.systemSeatNumber).replaceFirstChar { it.uppercase() }}Life=${player.lifeTotal}"
        }

        // Battlefield is a shared zone — group by controller.
        for (seat in listOf(1, 2)) {
            val battlefield =
                objects
                    .filter { zoneTypeOf(it) == ZoneType.Battlefield && it.controllerSeatId == seat }
                    .mapNotNull(::cardEntry)
            zoneLine("${prefix(seat)}battlefield", battlefield)?.let { lines += it }
        }

        // Hand: only the consulting seat's hand is visible information. The
        // seat's own in-flight stack cards ride along in the hand line — a
        // spell awaiting targets is still mid-cast from hand in Forge terms,
        // and carrying it lets target consults rebuild its ability instead of
        // degrading to the required-target fallback.
        val hand =
            objects
                .filter {
                    (zoneTypeOf(it) == ZoneType.Hand && zoneOwnerOf(it) == consultSeat) ||
                        (zoneTypeOf(it) == ZoneType.Stack && it.controllerSeatId == consultSeat)
                }.mapNotNull(::cardEntry)
        zoneLine("${prefix(consultSeat)}hand", hand)?.let { lines += it }

        // Graveyards and exile are public information for both seats.
        for (seat in listOf(1, 2)) {
            for ((zoneType, key) in listOf(ZoneType.Graveyard to "graveyard", ZoneType.Exile to "exile")) {
                val cards =
                    objects
                        .filter { zoneTypeOf(it) == zoneType && zoneOwnerOf(it) == seat }
                        // A face-down exiled card is hidden, and a token there is about to cease to exist.
                        // Face-down and unnamed exiled cards are reported under exile_unknown_cards.
                        .filterNot {
                            zoneType == ZoneType.Exile &&
                                (it.isFacedown || it.type == GameObjectType.Token || cardRepository.findNameByGrpId(it.grpId) == null)
                        }.mapNotNull(::cardEntry)
                zoneLine("${prefix(seat)}$key", cards)?.let { lines += it }
            }
        }

        val dynamicEffectCount =
            gsm.persistentAnnotationsList.count { ann ->
                ann.typeList.any {
                    it == AnnotationType.AddAbility_af5a ||
                        it == AnnotationType.RemoveAbility ||
                        it == AnnotationType.LayeredEffect
                }
            }
        val manaPoolCount = gsm.playersList.sumOf { it.manaPoolCount }
        val stackCount = objects.count { zoneTypeOf(it) == ZoneType.Stack }
        val combat =
            gsm.turnInfo.phase.name
                .contains("Combat", ignoreCase = true)
        return SnapshotProjection(
            lines = lines,
            projectedIds = projectedIds,
            allAttachmentTargetsByIid = allAttachmentTargetsByIid,
            attachmentTargetsByIid = attachmentTargetsByIid,
            unresolvedIds = unresolvedIds,
            dynamicEffectCount = dynamicEffectCount,
            manaPoolCount = manaPoolCount,
            stackCount = stackCount,
            stackAbilityIds = SnapshotStackImport.stackAbilities(gsm).mapTo(mutableSetOf()) { it.instanceId },
            combat = combat,
            exactPhase = hydratedPhaseOf(gsm, activeSeat) != null,
        )
    }

    private fun verifyFidelity(
        gsm: GameStateMessage,
        puzzle: Puzzle,
        projection: SnapshotProjection,
        bridge: GameBridge,
    ): SnapshotFidelityReport {
        val idToCard = idToCardOf(puzzle)
        val attachmentMismatchIds =
            buildList {
                addAll(projection.allAttachmentTargetsByIid.keys - projection.attachmentTargetsByIid.keys)
                addAll(
                    projection.attachmentTargetsByIid
                        .filter { (sourceId, targetId) ->
                            val source = idToCard[sourceId]
                            val target =
                                if (targetId in projection.projectedIds) {
                                    idToCard[targetId]
                                } else {
                                    bridge.getPlayer(SeatId(targetId))
                                }
                            source == null || target == null || source.entityAttachedTo !== target
                        }.keys,
                )
            }.distinct()
        val battlefieldZoneIds = battlefieldZoneIds(gsm)
        val pendingLegendIds = pendingLegendRuleIds(gsm, battlefieldZoneIds, idToCard)
        val characteristicMismatchIds =
            gsm.gameObjectsList
                .filter { source ->
                    val card = idToCard[source.instanceId] ?: return@filter false
                    hasCharacteristicMismatch(source, card, battlefieldZoneIds, source.instanceId in pendingLegendIds)
                }.map { it.instanceId }

        fun verifiedFeature(
            feature: String,
            count: Int,
            mismatchIds: List<Int>,
        ) = SnapshotFidelityFeature(
            feature = feature,
            status = if (mismatchIds.isEmpty()) "carried" else "mismatch",
            count = count,
            detail = mismatchIds.takeIf { it.isNotEmpty() }?.let { "${it.size} failed post-hydration verification" },
            instanceIds = mismatchIds,
        )
        val features =
            listOf(
                markedDamageFeature(
                    gsm.gameObjectsList.filter { it.instanceId in projection.projectedIds },
                    idToCard,
                    projection.heldDamageById,
                ),
                verifiedFeature("attachments", projection.allAttachmentTargetsByIid.size, attachmentMismatchIds),
                verifiedFeature("characteristics", idToCard.size, characteristicMismatchIds),
                unnamedExileFeature(gsm, projection.projectedIds),
                SnapshotFidelityFeature(
                    "unresolved_cards",
                    if (projection.unresolvedIds.isEmpty()) "carried" else "missing",
                    projection.unresolvedIds.size,
                    instanceIds = projection.unresolvedIds.sorted(),
                ),
                SnapshotFidelityFeature(
                    "dynamic_effects",
                    if (projection.dynamicEffectCount == 0) "carried" else "approximated",
                    projection.dynamicEffectCount,
                    projection.dynamicEffectCount.takeIf { it > 0 }?.let {
                        "recomputed from Forge card scripts where possible; characteristics are verified separately"
                    },
                ),
                SnapshotFidelityFeature(
                    "mana_pool",
                    if (projection.manaPoolCount == 0) "carried" else "missing",
                    projection.manaPoolCount,
                    projection.manaPoolCount.takeIf { it > 0 }?.let { "floating mana is not projected" },
                ),
                SnapshotStackImport.fidelity(projection.stackCount, projection.stackAbilityIds, projection.stackImport),
                SnapshotPlacementCorrections.namedCardFidelity(projection.clearedNamedCardIds),
                SnapshotFidelityFeature(
                    "combat_state",
                    "carried",
                    if (projection.combat) 1 else 0,
                    projection.combat.takeIf { it }?.let { "attackers and blockers are restored from object combat state" },
                ),
                SnapshotFidelityFeature(
                    "phase",
                    if (projection.exactPhase) "carried" else "approximated",
                    1,
                    if (projection.exactPhase) null else "no Forge step for the source phase; asked as MAIN1",
                ),
                SnapshotFidelityFeature("library_order", "unknown", 2, "hidden libraries use filler cards"),
            )
        return SnapshotFidelityReport(grade = "ungraded", features = features)
    }

    private data class SnapshotProjection(
        val lines: List<String>,
        val projectedIds: Set<Int>,
        val allAttachmentTargetsByIid: Map<Int, Int>,
        val attachmentTargetsByIid: Map<Int, Int>,
        val unresolvedIds: Set<Int>,
        val dynamicEffectCount: Int,
        val manaPoolCount: Int,
        val stackCount: Int,
        val stackAbilityIds: Set<Int>,
        var stackImport: SnapshotStackImport.Result = SnapshotStackImport.Result(),
        var clearedNamedCardIds: List<Int> = emptyList(),
        var heldDamageById: Map<Int, Int> = emptyMap(),
        val combat: Boolean,
        val exactPhase: Boolean,
    )

    /**
     * Counter state rides Counter annotations (state tier), one annotation per
     * (object, counter type). Emitted as `TYPE=N` specs the puzzle-format
     * counter parser accepts; counter types Forge doesn't know are dropped
     * with a log line rather than failing the whole hydration.
     */
    private fun counterSpecsByInstanceId(gsm: GameStateMessage): Map<Int, List<String>> {
        val result = mutableMapOf<Int, MutableList<String>>()
        for (ann in gsm.annotationsList + gsm.persistentAnnotationsList) {
            if (AnnotationType.Counter_803b !in ann.typeList) continue
            val count =
                ann.detailsList
                    .firstOrNull { it.key == DetailKeys.COUNT }
                    ?.valueInt32List
                    ?.firstOrNull() ?: continue
            val typeNumber =
                ann.detailsList
                    .firstOrNull { it.key == DetailKeys.COUNTER_TYPE }
                    ?.valueInt32List
                    ?.firstOrNull() ?: continue
            val iid = ann.affectedIdsList.firstOrNull() ?: continue
            if (count <= 0) continue
            val protoName = CounterType.forNumber(typeNumber)?.name
            val forgeName = protoName?.substringBefore('_')?.uppercase()
            val forgeType = forgeName?.let { name -> runCatching { ForgeCounterType.getType(name) }.getOrNull() }
            if (forgeType == null) {
                log.warn("Unknown counter type {} on iid={}, dropping", typeNumber, iid)
                continue
            }
            result.getOrPut(iid) { mutableListOf() } += "${forgeType.name}=$count"
        }
        return result
    }

    /**
     * Rebind every hydrated card carrying an `Id:` cross-reference to the
     * source game's instanceId. GameState keeps that mapping in its private
     * `idToCard`; puzzle application is already reflection-based upstream of
     * here, so reading it reflectively follows the established seam.
     */
    private fun rebindInstanceIds(
        puzzle: Puzzle,
        bridge: GameBridge,
    ) {
        val idToCard = idToCardOf(puzzle)
        for ((sourceIid, card) in idToCard) {
            bridge.bindInstanceId(ForgeCardId(card.id), InstanceId(sourceIid))
        }
        log.debug("Rebound {} instanceIds to source ids", idToCard.size)
    }

    /**
     * Move the game out of the main phase it was placed in to the snapshot's step, with priority for the
     * consulted seat, and restore the combat a step after attacks carries. Runs only after all cards
     * exist, before the imported position settles.
     */
    private fun restorePhase(
        gsm: GameStateMessage,
        puzzle: Puzzle,
        bridge: GameBridge,
        consultSeat: Int,
    ) {
        val activeSeat = activeSeatOf(gsm, consultSeat)
        val phase = hydratedPhaseOf(gsm, activeSeat)?.takeUnless { it in MAIN_PHASES } ?: return
        val game = bridge.getGame() ?: return
        val player = bridge.getPlayer(SeatId(consultSeat)) ?: return
        game.phaseHandler.devModeSet(PhaseType.smartValueOf(phase), game.phaseHandler.playerTurn, true, game.phaseHandler.turn)
        if (phase in AFTER_ATTACKS) restoreCombat(gsm, puzzle, game, activeSeat, phase)
        game.phaseHandler.setPriority(player)
        game.players.forEach { it.setHasPriority(it === player) }
        game.updateCombatForView()
    }

    private fun restoreCombat(
        gsm: GameStateMessage,
        puzzle: Puzzle,
        game: Game,
        activeSeat: Int,
        phase: String,
    ) {
        val blocksDeclared = phase != "COMBAT_DECLARE_ATTACKERS"
        val attackingPlayer = game.phaseHandler.playerTurn
        val combat = Combat(attackingPlayer)
        game.phaseHandler.combat = combat
        val cards = idToCardOf(puzzle)
        val attackers = gsm.gameObjectsList.filter { it.isCombatAttacker(activeSeat) }
        for (source in attackers) {
            val attacker = cards[source.instanceId] ?: continue
            val defender = cards[source.attackInfo.targetId] ?: attackingPlayer.singleOpponent
            combat.addAttacker(attacker, defender)
        }
        for (source in gsm.gameObjectsList.filter { it.controllerSeatId != activeSeat }) {
            val blocker = cards[source.instanceId] ?: continue
            for (attackerId in source.blockInfo.attackerIdsList) {
                val attacker = cards[attackerId]?.takeIf { combat.isAttacking(it) } ?: continue
                combat.addBlocker(attacker, blocker)
            }
        }
        for (source in attackers) {
            val attacker = cards[source.instanceId] ?: continue
            if (blocksDeclared ||
                source.blockState == BlockState.Blocked ||
                source.blockState == BlockState.Unblocked
            ) {
                combat.setBlocked(attacker, source.blockState == BlockState.Blocked || combat.getBlockers(attacker).isNotEmpty())
            }
        }
        if (blocksDeclared) {
            combat.orderBlockersForDamageAssignment()
            combat.orderAttackersForDamageAssignment()
        }
    }

    private fun idToCardOf(puzzle: Puzzle): Map<Int, forge.game.card.Card> {
        val field = forge.game.GameState::class.java.getDeclaredField("idToCard")
        field.isAccessible = true

        @Suppress("UNCHECKED_CAST")
        return field.get(puzzle) as Map<Int, forge.game.card.Card>
    }
}

private val MAIN_PHASES = setOf("MAIN1", "MAIN2")

/** Combat steps in which the attackers, and any blocks, are already declared. */
private val AFTER_ATTACKS =
    setOf(
        "COMBAT_DECLARE_ATTACKERS",
        "COMBAT_DECLARE_BLOCKERS",
        "COMBAT_FIRST_STRIKE_DAMAGE",
        "COMBAT_DAMAGE",
        "COMBAT_END",
    )

/**
 * The Forge phase name of the snapshot's phase and step, or null when the game stays in the first main phase
 * instead. That is an unstarted turn, a phase without its step, and a declare-attackers step without
 * attackers: the AI's "would I attack" judgement is main-phase shaped.
 *
 * A name, because Forge's phase enum cannot load before the catalog's localized text has.
 */
private fun hydratedPhaseOf(
    gsm: GameStateMessage,
    activeSeat: Int,
): String? =
    when (gsm.turnInfo.step) {
        Step.Untap -> "UNTAP"
        Step.Upkeep_a2cb -> "UPKEEP"
        Step.Draw_a2cb -> "DRAW"
        Step.BeginCombat_a2cb -> "COMBAT_BEGIN"
        Step.DeclareAttack_a2cb ->
            "COMBAT_DECLARE_ATTACKERS".takeIf { gsm.gameObjectsList.any { it.isCombatAttacker(activeSeat) } }
        Step.DeclareBlock_a2cb -> "COMBAT_DECLARE_BLOCKERS"
        Step.FirstStrikeDamage_a2cb -> "COMBAT_FIRST_STRIKE_DAMAGE"
        Step.CombatDamage_a2cb -> "COMBAT_DAMAGE"
        Step.EndCombat_a2cb -> "COMBAT_END"
        Step.End_a2cb -> "END_OF_TURN"
        Step.Cleanup_a2cb -> "CLEANUP"
        else ->
            when (gsm.turnInfo.phase) {
                Phase.Main1_a549 -> "MAIN1"
                Phase.Main2_a549 -> "MAIN2"
                else -> null
            }
    }

/**
 * Only the active player attacks. A non-active player's permanent can still show an attack from
 * an earlier combat, and a blocker can name such a permanent; neither is part of this combat.
 */
private fun GameObjectInfo.isCombatAttacker(activeSeat: Int): Boolean =
    attackState == AttackState.Attacking && controllerSeatId == activeSeat

/**
 * The seat whose turn the hydrated game is on. Without an active player in the turn info, the
 * seat whose permanents are attacking is active. When both seats show attackers, one of them from
 * an earlier combat, the defending seat decides in the declare-blockers step, so the attacking seat
 * is the other one; in any other step the deciding seat is taken. Without attackers, the deciding
 * seat, then the consult seat.
 */
private fun activeSeatOf(
    gsm: GameStateMessage,
    consultSeat: Int,
): Int {
    val playerSeats = gsm.playersList.map { it.systemSeatNumber }
    val decisionSeat = gsm.turnInfo.decisionPlayer.takeIf { it in playerSeats }
    val attackingSeats =
        gsm.gameObjectsList
            .filter { it.attackState == AttackState.Attacking && it.controllerSeatId in playerSeats }
            .mapTo(sortedSetOf()) { it.controllerSeatId }
    val attackingSeat =
        when {
            attackingSeats.size <= 1 -> attackingSeats.firstOrNull()
            decisionSeat == null -> null
            gsm.turnInfo.step.name
                .startsWith("DeclareBlock") -> attackingSeats.firstOrNull { it != decisionSeat }
            else -> decisionSeat
        }
    return sequenceOf(gsm.turnInfo.activePlayer.takeIf { it in playerSeats }, attackingSeat, decisionSeat, consultSeat)
        .firstOrNull { it != null && it in playerSeats }
        ?: playerSeats.first()
}

/**
 * Forge resolves a card's rules by name. A generated token named like a real card face (an
 * Illusion and Illusion // Reality) takes Forge's " Token" suffix so it is not rebuilt with that
 * card's rules.
 */
private fun generatedTokenName(
    obj: GameObjectInfo,
    name: String,
): String =
    if (obj.type == GameObjectType.Token && !obj.isCopy && StaticData.instance().commonCards.getRules(name, true) != null) {
        "$name Token"
    } else {
        name
    }

/**
 * Forge builds a two-faced card from either face's name in its front state. A permanent named by
 * its other face (a transformed or disturbed permanent, a modal card's back, a flipped card or a
 * melded pair) keeps that face only when the puzzle entry names the state explicitly. A token
 * copy of a two-faced permanent is built here too; other copies stay on the plain name.
 */
private fun permanentFaceEntry(name: String): String {
    val rules = StaticData.instance().commonCards.getRules(name, true) ?: return name
    val otherFace = rules.otherPart ?: return name
    if (!otherFace.name.equals(name, ignoreCase = true) || rules.mainPart.name.equals(name, ignoreCase = true)) return name
    val front = rules.mainPart.name
    return when (rules.splitType) {
        CardSplitType.Transform -> "$front|Transformed"
        CardSplitType.Modal -> "$front|Modal"
        CardSplitType.Flip -> "$front|Flipped"
        // The puzzle format reads '^' as a comma inside the partner's name.
        CardSplitType.Meld -> rules.meldWith.takeIf { it.isNotEmpty() }?.let { "$front|Meld:${it.replace(',', '^')}" } ?: name
        else -> name
    }
}

/**
 * Forge resolves a card's rules by name, so a generated token named like a two-faced card is
 * treated as two-faced but has one state, and the settled state copy fails on the missing face.
 * A token copy on the battlefield keeps the copied card's name, so it is built from that card
 * and marked a token. A melded permanent is two cards and its copy is one token, so a copy of
 * one stays a generated token.
 */
private fun isTwoFacedPermanent(name: String): Boolean {
    val rules = StaticData.instance().commonCards.getRules(name, true) ?: return false
    return rules.otherPart != null && rules.splitType != CardSplitType.Meld
}

/**
 * Forge's puzzle reader tests every `|`-separated field of a card entry against its option
 * words by prefix, the leading card name included, so a name that begins with an option word
 * takes that option: Melded Moxite reads as `Meld` and loses its card state. Option words begin
 * with a capital letter and card names resolve without regard to case, so the entry starts the
 * name with a lower-case letter.
 */
internal fun optionSafeName(entry: String): String = entry.replaceFirstChar { it.lowercaseChar() }

/** A `<seat>library=<name>;<name>` line with each name made [optionSafeName]. */
internal fun optionSafeLibraryLine(line: String): String =
    line.substringBefore('=') + "=" + line.substringAfter('=').split(';').joinToString(";", transform = ::optionSafeName)

/**
 * A creature still on the battlefield with lethal damage is waiting for state-based
 * actions, which the GSM shows have not run yet. Holding its damage one below
 * toughness keeps it, and everything attached to it, on the board the pending
 * prompt was asked about.
 */
private fun heldDamage(
    source: GameObjectInfo,
    card: forge.game.card.Card,
): Int =
    if (card.isInPlay && card.isCreature && !card.hasKeyword(Keyword.INDESTRUCTIBLE) && source.damage >= card.netToughness) {
        (card.netToughness - 1).coerceAtLeast(0)
    } else {
        source.damage
    }

/** A 0-toughness creature mid-resolution (an Army awaiting its counters) is removed by the next state check either way. */
private fun awaitsZeroToughnessDeath(source: GameObjectInfo): Boolean =
    isCreature(source) && source.hasToughness() && source.toughness.value <= 0

/**
 * Legendary permanents sharing a name under one controller on the snapshot's battlefield:
 * the legend rule is pending (typically its choice is the prompt being asked), and the
 * rebuilt game applies it when it settles.
 */
private fun pendingLegendRuleIds(
    gsm: GameStateMessage,
    battlefieldZoneIds: Set<Int>,
    cards: Map<Int, forge.game.card.Card>,
): Set<Int> =
    gsm.gameObjectsList
        .filter { it.zoneId in battlefieldZoneIds && SuperType.Legendary in it.superTypesList }
        .groupBy { it.controllerSeatId to cards[it.instanceId]?.name }
        .filter { (key, objects) -> key.second != null && objects.size > 1 }
        .values
        .flatten()
        .mapTo(mutableSetOf()) { it.instanceId }

private fun battlefieldZoneIds(gsm: GameStateMessage): Set<Int> =
    gsm.zonesList.filter { it.type == ZoneType.Battlefield }.mapTo(mutableSetOf()) { it.zoneId }

/** Marked damage matches what [heldDamage] wrote at restore: the GSM value, or one held below toughness (approximated). */
private fun markedDamageFeature(
    projected: List<GameObjectInfo>,
    cards: Map<Int, forge.game.card.Card>,
    written: Map<Int, Int>,
): SnapshotFidelityFeature {
    val sources = projected.filter { it.damage > 0 }
    val mismatchIds =
        sources
            .filter { source -> cards[source.instanceId].let { it == null || it.damage != written[source.instanceId] } }
            .map { it.instanceId }
    val heldIds =
        sources.filter { (written[it.instanceId] ?: it.damage) < it.damage }.map { it.instanceId } - mismatchIds.toSet()
    return SnapshotFidelityFeature(
        feature = "marked_damage",
        status =
            when {
                mismatchIds.isNotEmpty() -> "mismatch"
                heldIds.isNotEmpty() -> "approximated"
                else -> "carried"
            },
        count = sources.size,
        detail =
            when {
                mismatchIds.isNotEmpty() -> "${mismatchIds.size} failed post-hydration verification"
                heldIds.isNotEmpty() -> "${heldIds.size} lethal, held below toughness until state-based actions"
                else -> null
            },
        instanceIds = mismatchIds.ifEmpty { heldIds },
    )
}

private fun hasCharacteristicMismatch(
    source: GameObjectInfo,
    card: forge.game.card.Card,
    battlefieldZoneIds: Set<Int>,
    awaitsLegendRule: Boolean,
): Boolean {
    val leftBattlefield = isCreature(source) && card.isInPlay != (source.zoneId in battlefieldZoneIds)
    // A pending state-based action that took the card off also drops its battlefield-only modifiers.
    if (leftBattlefield && (awaitsZeroToughnessDeath(source) || awaitsLegendRule)) return false
    return leftBattlefield ||
        visibleTypeOf(source)?.matches(card.type) == false ||
        (isCreature(source) && source.hasPower() && card.netPower != source.power.value) ||
        (isCreature(source) && source.hasToughness() && card.netToughness != source.toughness.value)
}

private fun visibleTypeOf(source: GameObjectInfo): ForgeCardType? {
    val names =
        (source.superTypesList + source.cardTypesList + source.subtypesList)
            .map { it.name.substringBefore('_') }
            .filterNot { it.startsWith("None") }
    return names.takeIf { it.isNotEmpty() }?.let { ForgeCardType(it, false) }
}

private fun isCreature(source: GameObjectInfo): Boolean =
    wotc.mtgo.gre.external.messaging.Messages.CardType.Creature in source.cardTypesList

private fun ForgeCardType.matches(other: forge.card.CardTypeView): Boolean =
    coreTypes.toSet() == other.coreTypes.toSet() &&
        supertypes.toSet() == other.supertypes.toSet() &&
        subtypes.toSet() == other.subtypes.toSet()

/** Exiled cards that are face down or whose names are unknown are left out of the rebuilt exile rather than failing the consult. */
private fun unnamedExileFeature(
    gsm: GameStateMessage,
    projectedIds: Set<Int>,
): SnapshotFidelityFeature {
    val exileZoneIds = gsm.zonesList.filter { it.type == ZoneType.Exile }.mapTo(mutableSetOf()) { it.zoneId }
    val ids =
        gsm.gameObjectsList
            .filter { it.zoneId in exileZoneIds && it.type == GameObjectType.Card && it.instanceId !in projectedIds }
            .map { it.instanceId }
    return SnapshotFidelityFeature(
        feature = "exile_unknown_cards",
        status = if (ids.isEmpty()) "carried" else "approximated",
        count = ids.size,
        detail = ids.takeIf { it.isNotEmpty() }?.let { "${it.size} exiled cards face down or without a known name are left out" },
        instanceIds = ids,
    )
}

/** With a deck list, [SnapshotLibrary] reports the library contents and order in place of the filler note. */
private fun SnapshotFidelityReport.withLibrary(libraryFeatures: List<SnapshotFidelityFeature>?): SnapshotFidelityReport =
    if (libraryFeatures == null) {
        this
    } else {
        copy(features = features.flatMap { if (it.feature == "library_order") libraryFeatures else listOf(it) })
    }

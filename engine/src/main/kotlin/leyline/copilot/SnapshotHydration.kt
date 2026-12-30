package leyline.copilot

import forge.StaticData
import forge.card.CardSplitType
import forge.game.Game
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
import wotc.mtgo.gre.external.messaging.Messages.CounterType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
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
 * - carried: zone contents (battlefield/hand/graveyard/exile), commanders with
 *   their earlier casts ([SnapshotCommanders]), mana pools ([SnapshotManaPool]), tapped,
 *   summoning sickness, counters, marked damage (lethal damage is approximated:
 *   held one below toughness until state-based actions run), attachments, life totals,
 *   combat assignments, turn number, active player, and phase; stack abilities
 *   of either seat, the opponent's spells, and at a priority prompt the consult
 *   seat's own, as Forge stack entries ([SnapshotStackImport]); at any other prompt
 *   the seat's own spells ride the hand line so target consults can rebuild their ability
 * - the offered plays of exiled cards, from the prompt ([SnapshotExilePlays])
 * - the opponent's hand: as many cards as it holds, filler except for those
 *   the snapshot shows
 * - not yet carried: triggering objects of stack abilities, except what a
 *   becomes-target trigger such as ward was set off by, the X, kicker and
 *   modes of a spell, delayed triggers, commander damage, and the commander
 *   status of a card that is face down or under another player's control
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

    /**
     * The [prompt] to be answered decides where the consult seat's own spells go, see [SnapshotStackImport.spells],
     * and which exiled cards may be played, see [SnapshotExilePlays]. Without it no exiled card gets that permission.
     */
    fun hydrateWithReport(
        gsm: GameStateMessage,
        consultSeat: Int,
        cardRepository: CardRepository,
        engineSettings: EngineSettings = EngineSettings(),
        deckCards: List<Int>? = null,
        prompt: GREToClientMessage? = null,
    ): HydratedSnapshot {
        val projection = project(gsm, consultSeat, cardRepository, prompt)
        val library = SnapshotLibrary.project(gsm, consultSeat, deckCards, cardRepository)
        val lines = projection.lines + puzzleLibraryLines(library)
        log.info("Hydrating snapshot from {} state lines", lines.size)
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
                        importCurrentState(gsm, this, bridge, consultSeat, projection, prompt)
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
        prompt: GREToClientMessage?,
    ) {
        val game = checkNotNull(bridge.getGame())
        game.triggerHandler.setSuppressAllTriggers(true)
        try {
            rebindInstanceIds(puzzle, bridge)
            SnapshotStackImport.placeSpells(bridge, idToCardOf(puzzle), SnapshotStackImport.spells(gsm, consultSeat, prompt))
            SnapshotPlacementCorrections.restoreLifeTotals(gsm, bridge)
            SnapshotPlacementCorrections.restoreHands(gsm, idToCardOf(puzzle), bridge)
            projection.clearedNamedCardIds = SnapshotPlacementCorrections.clearSetupNamedCards(idToCardOf(puzzle))
            SnapshotEnteredThisTurn.restore(gsm, idToCardOf(puzzle), game)
            // Drop grants that only held while every placed card counted as entered this turn.
            game.action.checkStaticAbilities(false)
            projection.uncertainSagas = SnapshotGainedAbilities.restoreChapters(gsm, prompt, bridge, idToCardOf(puzzle))
            reconcileVisibleTypes(gsm, puzzle)
            restoreAttachments(gsm, puzzle, bridge, projection)
            restoreGrantedKeywords(gsm, puzzle)
            // Statics that read combat roles or tap state must apply before power and toughness are reconciled.
            SnapshotPhase.restorePhase(gsm, idToCardOf(puzzle), bridge, consultSeat, projection.phase)
            restorePermanentFlags(gsm, puzzle)
            game.action.checkStaticAbilities(false)
            reconcilePowerAndToughness(gsm, puzzle)
            projection.heldDamageById = restoreMarkedDamage(gsm, puzzle)
            projection.stackImport = SnapshotStackImport.import(gsm, bridge, idToCardOf(puzzle), projection.spellIds)
            bridge.getPlayer(SeatId(consultSeat))?.let {
                projection.exilePlays = SnapshotExilePlays.restore(it, idToCardOf(puzzle), prompt)
            }
        } finally {
            game.triggerHandler.setSuppressAllTriggers(false)
        }
    }

    /**
     * Re-assert each battlefield card's tap state from the GSM after puzzle
     * application. Placement replays enters-the-battlefield replacements
     * (e.g. a pay-life-or-enter-tapped land) whose unanswered prompt defaults
     * can tap a card the source game shows untapped — the GSM is the truth.
     * Restore the underlying sickness flag separately from effective creature sickness.
     */
    private fun restorePermanentFlags(
        gsm: GameStateMessage,
        puzzle: Puzzle,
    ) {
        val sources = gsm.gameObjectsList.associateBy { it.instanceId }
        for ((sourceIid, card) in idToCardOf(puzzle)) {
            val source = sources[sourceIid] ?: continue
            if (!card.isInPlay) continue
            if (card.isTapped != source.isTapped) card.isTapped = source.isTapped
            // Keep the effective creature flag from the source if a rebuilt creature lost its haste.
            if (source.forgeFirstTurnControlled && (!card.isCreature || card.hasKeyword(Keyword.HASTE))) {
                card.setSickness(true)
            }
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
            // Bestowed, a creature card is an Aura until it is unattached; only that state lets it be attached.
            if (card.isInPlay && card.hasKeyword(Keyword.BESTOW) && SubType.Aura in source.subtypesList) card.animateBestow()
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
        prompt: GREToClientMessage? = null,
    ): SnapshotProjection {
        // Forge's phase enum reads localized names when it loads.
        ForgeCatalog.initializeLocalization()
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
        val commanders = SnapshotCommanders.of(gsm)
        val playerSeats = gsm.playersList.mapTo(mutableSetOf()) { it.systemSeatNumber }
        val activeSeat = activeSeatOf(gsm, consultSeat)
        val battlefieldIds =
            objects
                .filter { zoneTypeOf(it) == ZoneType.Battlefield }
                .mapTo(mutableSetOf()) { it.instanceId }
        val copies = SnapshotCopies.from(gsm, battlefieldIds)

        fun definitionName(obj: GameObjectInfo): String? =
            cardRepository.findNameByGrpId(copies.grpId(obj))?.takeIf { copies.canPlaceDefinition(obj, it) }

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
                        (it.isFacedown || definitionName(it) != null)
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
                typeNamesOf(obj).ifEmpty { listOf("Creature") }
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
                    definitionName(obj)?.let { name ->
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
                    copies.grpId(obj),
                    obj.instanceId,
                )
                return null
            }
            projectedIds += obj.instanceId
            return buildString {
                append(entry)
                append("|Id:").append(obj.instanceId)
                copies.unlockedDoors(obj.instanceId).forEach { append("|UnlockedRoom:").append(it) }
                if (obj.isTapped) append("|Tapped")
                if (obj.hasSummoningSickness) append("|SummonSick")
                append(commanders.puzzleOptions(obj))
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
        val phase = SnapshotPhase.of(gsm, activeSeat, prompt)

        lines += "ActivePlayer=P${activeSeat - 1}"
        // Cards are placed in a main phase, because placement can invoke mana decisions before Forge
        // initializes combat. SnapshotPhase.restorePhase moves the game to any other step once every card exists.
        lines += "ActivePhase=${(phase?.takeIf { it.isMain } ?: PhaseType.MAIN1).name}"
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

        // Hand: only the consulting seat's hand is visible information; the
        // opponent's is filler up to its size. The consulting seat's own spells
        // on the stack are placed in the hand line too. At a priority prompt
        // SnapshotStackImport.placeSpells moves them to the stack. Otherwise they
        // stay, because a spell awaiting targets is still mid-cast from hand in
        // Forge terms, and target consults rebuild its ability from there.
        val hand =
            objects
                .filter {
                    (zoneTypeOf(it) == ZoneType.Hand && zoneOwnerOf(it) == consultSeat) ||
                        (zoneTypeOf(it) == ZoneType.Stack && it.controllerSeatId == consultSeat)
                }.mapNotNull(::cardEntry)
        zoneLine("${prefix(consultSeat)}hand", hand)?.let { lines += it }

        // The number of cards in the opponent's hand is public. Those the snapshot shows are placed as they are.
        // Spells are placed there too, as above, until SnapshotStackImport.placeSpells moves them to the stack.
        val stackSpells = SnapshotStackImport.spells(gsm, consultSeat, prompt)
        var hiddenHandCount = 0
        for (seat in listOf(1, 2) - consultSeat) {
            val cards =
                gsm.zonesList.filter { it.type == ZoneType.Hand && it.ownerSeatId == seat }.flatMap { zone ->
                    val shown = objects.filter { it.zoneId == zone.zoneId && !it.isFacedown }.associateBy { it.instanceId }
                    zone.objectInstanceIdsList.map { id ->
                        shown[id]?.takeIf { SnapshotLibrary.isKnown(it.grpId, cardRepository) }?.let(::cardEntry) ?: run {
                            hiddenHandCount++
                            // Filler for a hidden card takes its id; a shown card's traits do not belong on filler.
                            optionSafeName(SnapshotLibrary.FILLER_CARD) + if (id in shown) "" else "|Id:$id"
                        }
                    }
                }
            val spells = stackSpells.filter { it.controllerSeatId == seat && !it.isFacedown }.mapNotNull(::cardEntry)
            zoneLine("${prefix(seat)}hand", cards + spells)?.let { lines += it }
        }

        for (seat in listOf(1, 2)) {
            val command = objects.filter { it.instanceId in commanders.inCommandZone && it.ownerSeatId == seat }
            zoneLine("${prefix(seat)}command", command.mapNotNull(::cardEntry))?.let { lines += it }
        }

        lines += SnapshotManaPool.lines(gsm, ::prefix)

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
        val spellIds = stackSpells.mapTo(mutableSetOf()) { it.instanceId }
        val ownStackCardCount =
            objects.count { zoneTypeOf(it) == ZoneType.Stack && it.controllerSeatId == consultSeat && it.instanceId !in spellIds }
        val combat =
            gsm.turnInfo.phase.name
                .contains("Combat", ignoreCase = true)
        return SnapshotProjection(
            lines = lines,
            projectedIds = projectedIds,
            allAttachmentTargetsByIid = allAttachmentTargetsByIid,
            attachmentTargetsByIid = attachmentTargetsByIid,
            unresolvedIds = unresolvedIds,
            commanders = commanders,
            dynamicEffectCount = dynamicEffectCount,
            ownStackCardCount = ownStackCardCount,
            spellIds = spellIds,
            stackAbilityIds = SnapshotStackImport.stackAbilities(gsm).mapTo(mutableSetOf()) { it.instanceId },
            hiddenHandCount = hiddenHandCount,
            combat = combat,
            phase = phase,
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
                SnapshotExilePlays.fidelity(projection.exilePlays),
                projection.commanders.fidelity(projection.projectedIds, idToCard),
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
                SnapshotGainedAbilities.fidelity(gsm, bridge, idToCard, projection.uncertainSagas),
                SnapshotManaPool.fidelity(gsm, bridge, idToCard),
                SnapshotStackImport.fidelity(
                    projection.ownStackCardCount,
                    projection.stackAbilityIds + projection.spellIds,
                    projection.stackImport,
                ),
                SnapshotPlacementCorrections.namedCardFidelity(projection.clearedNamedCardIds),
                SnapshotFidelityFeature(
                    "combat_state",
                    "carried",
                    if (projection.combat) 1 else 0,
                    projection.combat.takeIf { it }?.let { "attackers and blockers are restored from object combat state" },
                ),
                SnapshotFidelityFeature(
                    "phase",
                    if (projection.phase != null) "carried" else "approximated",
                    1,
                    if (projection.phase != null) null else "source phase and step asked as MAIN1",
                ),
                SnapshotFidelityFeature("library_order", "unknown", 2, "hidden libraries use filler cards"),
                SnapshotFidelityFeature(
                    "opponent_hand",
                    if (projection.hiddenHandCount == 0) "carried" else "unknown",
                    projection.hiddenHandCount,
                    projection.hiddenHandCount.takeIf { it > 0 }?.let { "filler cards for the hidden cards in the opponent's hand" },
                ),
            )
        return SnapshotFidelityReport(
            grade = "ungraded",
            features = features,
            restoredPlayIds = projection.exilePlays.restoredIds,
        )
    }

    private data class SnapshotProjection(
        val lines: List<String>,
        val projectedIds: Set<Int>,
        val allAttachmentTargetsByIid: Map<Int, Int>,
        val attachmentTargetsByIid: Map<Int, Int>,
        val unresolvedIds: Set<Int>,
        val commanders: SnapshotCommanders,
        val dynamicEffectCount: Int,
        val ownStackCardCount: Int,
        val spellIds: Set<Int>,
        val stackAbilityIds: Set<Int>,
        val hiddenHandCount: Int,
        var stackImport: SnapshotStackImport.Result = SnapshotStackImport.Result(),
        var exilePlays: SnapshotExilePlays.Result = SnapshotExilePlays.Result(),
        var clearedNamedCardIds: List<Int> = emptyList(),
        var uncertainSagas: Set<Int> = emptySet(),
        var heldDamageById: Map<Int, Int> = emptyMap(),
        val combat: Boolean,
        val phase: PhaseType?,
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

    private fun idToCardOf(puzzle: Puzzle): Map<Int, forge.game.card.Card> {
        val field = forge.game.GameState::class.java.getDeclaredField("idToCard")
        field.isAccessible = true

        @Suppress("UNCHECKED_CAST")
        return field.get(puzzle) as Map<Int, forge.game.card.Card>
    }
}

/**
 * Only the active player attacks. A non-active player's permanent can still show an attack from
 * an earlier combat, and a blocker can name such a permanent; neither is part of this combat.
 */
internal fun GameObjectInfo.isCombatAttacker(activeSeat: Int): Boolean =
    attackState == AttackState.Attacking && controllerSeatId == activeSeat

/**
 * The seat whose turn the hydrated game is on. Without an active player in the turn info, the
 * seat whose permanents are attacking is active. When both seats show attackers, one of them from
 * an earlier combat, the defending seat decides in the declare-blockers step, so the attacking seat
 * is the other one; in any other step the deciding seat is taken. Without attackers, the deciding
 * seat, then the consult seat.
 */
internal fun activeSeatOf(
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

private fun visibleTypeOf(source: GameObjectInfo): ForgeCardType? =
    typeNamesOf(source).takeIf { it.isNotEmpty() }?.let { ForgeCardType(it, false) }

/** The types of [source] as Forge spells them. */
private fun typeNamesOf(source: GameObjectInfo): List<String> =
    (source.superTypesList + source.cardTypesList).map { it.name.substringBefore('_') }.filterNot { it.startsWith("None") } +
        source.subtypesList
            .map { it.name.substringBefore('_') }
            .filterNot { it.startsWith("None") }
            .map { forgeSubtypes[it] ?: it }

/** Forge's subtypes that carry a hyphen, apostrophe or space, such as Urza's and Power-Plant, by their name without it. */
private val forgeSubtypes: Map<String, String> by lazy {
    ForgeCardType
        .getSortedSubTypes()
        .filterNot { name -> name.all(Char::isLetter) }
        .associateBy { it.filter(Char::isLetter) }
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

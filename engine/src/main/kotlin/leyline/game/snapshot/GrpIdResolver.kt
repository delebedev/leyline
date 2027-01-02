package leyline.game.snapshot

import forge.ImageKeys
import forge.StaticData
import forge.card.GamePieceType
import forge.game.card.Card
import forge.game.card.CardState
import leyline.DevCheck
import leyline.bridge.types.copiedFaceName
import leyline.game.data.CardRepository
import leyline.game.state.GameBridge
import leyline.game.state.TokenIdentityRegistry
import org.slf4j.LoggerFactory

/**
 * Single resolution path from a live Forge [Card] to its client grpId.
 *
 * One chain, four cases — handled exhaustively here so callers don't reimplement
 * the branches:
 *
 * 1. Cards Forge flags as emblems resolve to the universal emblem identity. The other
 *    [GamePieceType.EFFECT] cards return 0. Of those, The Ring and The Monarch get their
 *    emblem identity from [EmblemSnapshot]; the rest (Puzzle Goal, Radiation, City's Blessing,
 *    DetachedCardEffect, keywordEffect) are engine bookkeeping without a client-DB row, which
 *    the projection layer drops via `(gamePieceType==EFFECT && grpId==0)`.
 * 2. Token piece-typed cards (`isToken==true`):
 *    - A token that has become a copy of another card (`isCloned`) resolves by the
 *      copied face's definition, unregistered.
 *    - Cached entry in [TokenIdentityRegistry] wins (stable across diff ticks).
 *    - Prepared-spell exile copy ([PreparedSpell.isCopy]) — TOKEN-piece-typed but
 *      represents a normal castable spell; resolve as its creature's spell face.
 *    - `card.copiedPermanent != null` — resolve the definition retained by the copy.
 *    - Source-linked token identity with the live token's script, or with its name where
 *      either side has no script; a granted ability can create a different token from its
 *      host's linked identity.
 *    - Token-script or name fallback when the source mapping is absent or mismatched.
 * 3. Face-down alternate-state cards (Foretell / Disguise) — `card.name` is
 *    empty while face-down. Resolve via the Original state's name.
 * 4. Standard non-token — look up the active face's definition, independently of
 *    any name-changing effect. Use the any-face lookup for DFC back faces.
 *
 * Token grpIds get registered in [TokenIdentityRegistry] on first resolve so the
 * chain self-stabilizes across reallocation of `Card.id` through zone moves.
 *
 * Used by [SnapshotCapture.captureCard] (every observable card, once per tick) and
 * by [GameBridge.resolveGrpId] (live-Forge consumers in the runtime path —
 * action handling that holds a Forge [Card] without a [CardSnapshot] in scope).
 */
object GrpIdResolver {
    private val log = LoggerFactory.getLogger(GrpIdResolver::class.java)

    /**
     * Names already reported as missing from the client card DB. Snapshots run
     * 100s of times per game and `card.name` is stable across them, so without
     * dedup a single missing card emits an error per tick (observed: 1631
     * errors / 71s game when a Forge-only card name is in the deck).
     *
     * **Scope: JVM-static (per resolver-singleton lifetime).** In a multi-game
     * batch (e.g. simclient batch run) the same missing card name only logs
     * ERROR once across the whole batch — downstream telemetry that counts
     * per-game ERROR events will under-report missing cards in games 2..N.
     * This is intentional: a missing card is a deck/DB drift problem, not a
     * per-game one, and a single ERROR suffices to surface it.
     *
     * Soft cap [MAX_REPORTED_MISSING] bounds memory if a runaway deck contains
     * many missing names; further misses past the cap go unreported.
     */
    private val reportedMissingCardNames: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet()
    private val reportedUnsupportedCardNames: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet()
    private const val MAX_REPORTED_MISSING = 256

    private fun reportMissingOnce(
        kind: String,
        name: String,
        forgeId: Int,
    ) {
        if (reportedMissingCardNames.size >= MAX_REPORTED_MISSING) return
        if (reportedMissingCardNames.add(name)) {
            log.error("$kind grpId=0 for card '{}' (forgeId={}): not in client card DB", name, forgeId)
        }
    }

    private fun reportUnsupportedOnce(
        kind: String,
        name: String,
        forgeId: Int,
    ) {
        if (reportedUnsupportedCardNames.size >= MAX_REPORTED_MISSING) return
        val key = "$kind:$name"
        if (reportedUnsupportedCardNames.add(key)) {
            log.warn("$kind uses unsupported card '{}' (forgeId={}); projecting fallback grpId", name, forgeId)
        }
    }

    /**
     * Resolve grpId for [card]. See class KDoc for the chain.
     *
     * @param instanceId client instanceId for [TokenIdentityRegistry] cache lookups.
     *   `0` skips the cache (use when no instance has been allocated yet).
     */
    fun resolve(
        card: Card,
        cards: CardRepository,
        instanceId: Int = 0,
        tokenRegistry: TokenIdentityRegistry = TokenIdentityRegistry(),
        printing: Int? = null,
    ): Int = resolveChain(card, cards, instanceId, tokenRegistry, printing, quiet = false)

    /**
     * Resolve grpId for [card] without side effects: reads a registered token identity for
     * [instanceId] but never registers one, and a miss returns [GameBridge.FALLBACK_GRPID]
     * without logging or failing a dev check. For lookups whose miss has a working fallback.
     */
    fun peek(
        card: Card,
        cards: CardRepository,
        instanceId: Int,
        tokenRegistry: TokenIdentityRegistry,
        printing: Int? = null,
    ): Int =
        instanceId.takeIf { card.isToken && !card.isCloned && it != 0 }?.let(tokenRegistry::resolve)
            ?: resolveChain(card, cards, instanceId = 0, tokenRegistry = tokenRegistry, printing = printing, quiet = true)

    @Suppress(
        // Each branch is a distinct case in the chain (EFFECT, token cache, prepared
        // copy, copy permanent, standard token, foretold, regular) — collapsing
        // them into a single tail expression would lose the registry-write side
        // effects per branch.
        "ReturnCount",
        "CyclomaticComplexMethod",
    )
    private fun resolveChain(
        card: Card,
        cards: CardRepository,
        instanceId: Int,
        tokenRegistry: TokenIdentityRegistry,
        printing: Int?,
        quiet: Boolean,
    ): Int {
        if (card.type.isDungeon) return DungeonSnapshot.grpId(card.name, cards) ?: GameBridge.FALLBACK_GRPID
        if (card.isEmblem) return EmblemSnapshot.GRP_ID
        if (card.gamePieceType == GamePieceType.EFFECT) return 0

        if (card.isToken) {
            // 0. A token that has become a copy of another card (Vizier of Many Faces' embalm
            // token copying a creature) shows the card it copies, like a nontoken clone. Its
            // registered identity is the token it entered as, so this runs first and registers
            // nothing: when the copy effect ends, the token shows its own identity again.
            if (card.isCloned) {
                (resolveByName(card.currentState.name, cards) ?: resolveTokenByName(card, cards))?.let { return it }
            }

            // 1. Registry cache — stable across diff ticks
            tokenRegistry.resolve(instanceId)?.let { return it }

            // 2. Prepared-spell copy — Forge marks the alt face copy as TOKEN-piece
            // typed, but it represents a normal castable spell. Resolve as its
            // creature's spell face, which survives the Forge `Card.id` reallocation
            // that happens when the copy moves Exile → Stack on cast.
            //
            // This branch must run BEFORE the token-spawning-ability path
            // (a prepared copy is `isToken==true` but doesn't have a
            // `tokenSpawningAbility.hostCard`, so the standard token resolution would
            // fall through to `DevCheck.fail`).
            PreparedSpell.resolveCopyGrpId(card, cards)?.let { preparedGrpId ->
                if (instanceId != 0) tokenRegistry.register(instanceId, preparedGrpId)
                return preparedGrpId
            }

            // 3. Copy token — resolve the definition retained by the copy.
            val copiedPermanent = card.copiedPermanent
            if (copiedPermanent != null) {
                val sourceGrpId =
                    resolveCopiedPermanentGrpId(copiedPermanent, cards)
                        ?: run {
                            if (!quiet) reportMissingOnce("copy token", copiedPermanent.name, card.id)
                            return GameBridge.FALLBACK_GRPID
                        }
                if (instanceId != 0) tokenRegistry.register(instanceId, sourceGrpId)
                return sourceGrpId
            }

            // 4. Standard token — AbilityIdToLinkedTokenGrpId lookup
            val tokenGrpId = resolveTokenGrpId(card, cards)
            if (tokenGrpId != null) {
                if (instanceId != 0) tokenRegistry.register(instanceId, tokenGrpId)
                return tokenGrpId
            }

            resolveTokenByName(card, cards)?.let { nameGrpId ->
                if (instanceId != 0) tokenRegistry.register(instanceId, nameGrpId)
                return nameGrpId
            }
            if (quiet) return GameBridge.FALLBACK_GRPID
            reportMissingOnce("token", card.name, card.id)
            DevCheck.fail { "token grpId=0 for '${card.name}' (forgeId=${card.id})" }
            return GameBridge.FALLBACK_GRPID
        }

        // Foretold cards are face-down in exile — Forge's `card.name` is "" while
        // face-down, which would crash the strict resolver. Look up via the
        // Original state's name (the underlying card identity) instead.
        if (Foretell.isForetold(card)) {
            if (printing != null) return printing
            val originalName =
                card.getOriginalState(forge.card.CardStateName.Original)?.name ?: card.name
            return resolveByName(originalName, cards)
                ?: GameBridge.FALLBACK_GRPID
        }

        if (printing != null && !card.isCloned) {
            if (FaceDown.kind(card) != null || (card.isRoom && !card.isInZone(forge.game.zone.ZoneType.Stack))) return printing
            if (card.currentState.stateName == forge.card.CardStateName.Original) return printing
            cards.findLinkedFaceByName(printing, card.currentState.name)?.let { return it }
        }

        // Supported face-down cards retain their underlying grpId while their
        // visible identity is suppressed by ObjectMapper.
        if (FaceDown.kind(card) != null) {
            val originalName =
                card.getOriginalState(forge.card.CardStateName.Original)?.name ?: card.name
            return resolveByName(originalName, cards)
                ?: GameBridge.FALLBACK_GRPID
        }

        if ((card.isInZone(forge.game.zone.ZoneType.Stack) && card.isSplitCard) || card.isSpecialized) {
            val parentName = card.getOriginalState(forge.card.CardStateName.Original)?.name
            val parentGrpId = parentName?.let(cards::findGrpIdByName)
            parentGrpId
                ?.let { cards.findLinkedFaceByName(it, card.currentState.name) }
                ?.let { return it }
        }

        // Rooms (split enchantments with two doors) carry the parent grpId
        // everywhere except on the stack — Forge's active state flips to
        // LeftSplit / RightSplit when a door unlocks, but the projected card
        // identity must remain the parent (Original) so the client renders the
        // full room with both door names + abilities. Look up via Original
        // state's name when off-stack; let the stack branch fall through to
        // the active-state name for the per-door face grpId.
        if (card.isRoom && !card.isInZone(forge.game.zone.ZoneType.Stack)) {
            val originalName =
                card.getOriginalState(forge.card.CardStateName.Original)?.name?.takeIf { it.isNotEmpty() }
                    ?: card.currentState.name
            resolveByName(originalName, cards)?.let { return it }
        }

        // Primary-face lookup, falling back to any-face for DFC back faces
        // (e.g. saga transforms to Echo of Death's Wail — the back face lives in
        // the Arena DB under a non-primary flag; findGrpIdByName misses it).
        return resolveCloneSourceGrpId(card, cards)
            ?: resolveByCardName(card, cards)
            ?: unsupportedNonDbFallback(card, quiet)
            ?: run {
                if (quiet) return GameBridge.FALLBACK_GRPID
                reportMissingOnce("standard", card.name, card.id)
                DevCheck.fail { "grpId=0 for '${card.name}' (forgeId=${card.id}): not in client card DB" }
                GameBridge.FALLBACK_GRPID
            }
    }

    /** Resolve token grpId via source card's AbilityIdToLinkedTokenGrpId mapping. */
    private fun resolveTokenGrpId(
        card: Card,
        cards: CardRepository,
    ): Int? = resolveLinkedTokenGrpId(card.tokenSpawningAbility?.hostCard, card.currentState.name, tokenScript(card), cards)

    private fun resolveLinkedTokenGrpId(
        sourceCard: Card?,
        tokenName: String,
        script: String?,
        cards: CardRepository,
    ): Int? {
        if (sourceCard == null) return null
        // Try current state name first (e.g. "Pest Problem" for adventure on stack),
        // then primary face name as fallback. Token mappings in Arena DB can be on
        // either face — adventure tokens map from the adventure face grpId.
        val sourceGrpId =
            resolveByCardName(sourceCard, cards)
                ?: return null
        // One card can make several tokens of one name (Wurmcoil Engine), so the script decides before the name.
        return cards
            .findByGrpId(sourceGrpId)
            ?.tokenGrpIds
            ?.values
            ?.firstOrNull { script != null && cards.findTokenScript(it) == script }
            ?: cards.tokenGrpIdForCard(sourceGrpId, tokenName)?.takeIf {
                script == null || cards.findTokenScript(it) == null
            }
    }

    /** The cloned state retains the copied definition even if its origin changes zones or characteristics. */
    internal fun resolveCopiedFace(
        state: CardState,
        origin: Card,
        cards: CardRepository,
    ): Int? {
        val script = tokenScript(state.imageKey)
        return if (script != null) {
            resolveLinkedTokenGrpId(origin.tokenSpawningAbility?.hostCard, state.name, script, cards)
                ?: cards.findTokenGrpIdByScript(script)
                ?: cards.findTokenGrpIdByName(state.name)
        } else {
            resolveByName(state.name, cards) ?: state.flavorName?.let { resolveByName(it, cards) }
        }
    }

    private fun resolveByCardName(
        card: Card,
        cards: CardRepository,
    ): Int? =
        resolveByName(card.currentState.name, cards)
            ?: card.currentState.flavorName?.let { resolveByName(it, cards) }
            ?: card.getOriginalState(forge.card.CardStateName.Original)?.name?.takeIf { it.isNotEmpty() }?.let {
                resolveByName(it, cards)
            }

    private fun resolveCloneSourceGrpId(
        card: Card,
        cards: CardRepository,
    ): Int? {
        val candidates = mutableListOf<Card>()
        card.cloneOrigin?.let { candidates += it }
        if (card.isCloned) {
            candidates += card.remembered.filterIsInstance<Card>()
        }
        return candidates.firstNotNullOfOrNull { source ->
            if (source.isToken) {
                resolveTokenByName(source, cards) ?: resolveByCardName(source, cards)
            } else {
                resolveByCardName(source, cards)
            }
        }
    }

    private fun resolveCopiedPermanentGrpId(
        copiedPermanent: Card,
        cards: CardRepository,
    ): Int? =
        if (copiedPermanent.isToken) {
            // Prefer the prototype's exact face: some faces share the parent
            // card's picture, which is only a fallback if the copy was renamed.
            resolveTokenByName(copiedPermanent, cards)
                ?: tokenScript(copiedPermanent)
                    ?.let {
                        StaticData
                            .instance()
                            .allTokens
                            .getTokenRules(it)
                            ?.mainPart
                            ?.name
                    }?.let(cards::findTokenGrpIdByName)
                ?: cards.findGrpIdByNameAnyFace(copiedPermanent.currentState.name)
                ?: copiedPermanent.copiedFaceName()?.let(cards::findGrpIdByNameAnyFace)
                ?: resolveByCardName(copiedPermanent, cards)
        } else {
            resolveByCardName(copiedPermanent, cards)
        }

    private fun unsupportedNonDbFallback(
        card: Card,
        quiet: Boolean,
    ): Int? {
        val originalName = card.getOriginalState(forge.card.CardStateName.Original)?.name.orEmpty()
        if (card.isCloned && card.cloneOrigin == null && !card.remembered.iterator().hasNext()) {
            if (!quiet) reportUnsupportedOnce("clone", card.name.ifEmpty { originalName }, card.id)
            return GameBridge.FALLBACK_GRPID
        }
        if (card.currentStateName == forge.card.CardStateName.FaceDown && card.name.isEmpty() && originalName.isNotEmpty()) {
            if (!quiet) reportUnsupportedOnce("face-down", originalName, card.id)
            return GameBridge.FALLBACK_GRPID
        }
        return null
    }

    private fun resolveByName(
        name: String,
        cards: CardRepository,
    ): Int? =
        cards.findGrpIdByName(name)
            ?: cards.findGrpIdByNameAnyFace(name)

    private fun resolveTokenByName(
        card: Card,
        cards: CardRepository,
    ): Int? =
        tokenScript(card)
            ?.let(cards::findTokenGrpIdByScript)
            ?: cards.findTokenGrpIdByName(card.currentState.name)
            ?: card.currentState.flavorName?.let(cards::findTokenGrpIdByName)

    private fun tokenScript(card: Card): String? = tokenScript(card.imageKey)

    private fun tokenScript(imageKey: String): String? = ImageKeys.getTokenImageName(imageKey)?.substringBefore('|')
}

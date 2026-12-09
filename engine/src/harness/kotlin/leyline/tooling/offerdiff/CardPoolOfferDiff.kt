package leyline.tooling.offerdiff

import forge.StaticData
import forge.game.card.Card
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import leyline.bridge.ActionAvailability
import leyline.bridge.Affordability
import leyline.bridge.ManaAffordabilityBound
import leyline.bridge.NonInteractiveScope
import leyline.bridge.OfferDiff
import leyline.bridge.OfferDiffBucket
import leyline.bridge.OfferDiffDiagnostics
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.types.SeatId
import leyline.game.data.CardRepository
import leyline.tooling.headless.HeadlessResponseMode
import leyline.tooling.headless.MatchFlowHarness

/**
 * Runs [OfferDiff] over a list of cards, one game state per card and zone.
 *
 * Each state puts the card into one zone it can occupy, on the player's side at their first
 * main phase, with lands that make enough mana of every colour, creatures for
 * sacrifice, mutate and target costs, and spare cards to discard. The diff runs
 * on the one priority window that state publishes.
 */
class CardPoolOfferDiff(
    private val cardRepository: CardRepository,
    private val zones: List<ZoneType> = DEFAULT_ZONES,
) {
    /** Result for one card in one zone. */
    data class ZoneResult(
        val card: String,
        val zone: ZoneType,
        /** Forge's plays for the card in this zone, beyond the ordinary hand cast and land play. */
        val extraPlays: List<String>,
        /** Differences on the card under test. */
        val findings: List<OfferDiffDiagnostics.Finding>,
        /** Differences outside the card in this zone: the fixed cards every state carries, and the card elsewhere. */
        val baselineFindings: List<OfferDiffDiagnostics.Finding> = emptyList(),
        val failures: Map<String, Int> = emptyMap(),
        /** Why no window was compared: the card failed to load or the game threw. */
        val error: String? = null,
        /** Forge knows the card, but it is not in the zone at the window, such as an Aura with nothing to enchant. */
        val notPlaceable: Boolean = false,
    ) {
        val verdict: Verdict get() = Verdict.of(this)
    }

    /**
     * One card-and-zone outcome, strongest first. A card's overall verdict is
     * the strongest over its zones that ran.
     */
    enum class Verdict {
        Error,
        EnumerationGap,
        ProjectionDrop,
        Unaccounted,
        OverOffer,
        InactiveAffordability,
        Agrees,
        NoSignal,

        /** The board cannot hold the card in this zone, such as an Aura with nothing to enchant. */
        NotPlaceable,
        ;

        companion object {
            fun of(result: ZoneResult): Verdict {
                val unnamed =
                    result.findings
                        .filter { it.key.rule == null }
                        .map { it.key.bucket }
                        .toSet()
                val buckets = result.findings.map { it.key.bucket }.toSet()
                return when {
                    result.notPlaceable -> NotPlaceable
                    result.error != null || result.failures.isNotEmpty() -> Error
                    OfferDiffBucket.EnumerationGap in unnamed -> EnumerationGap
                    OfferDiffBucket.ProjectionDrop in unnamed -> ProjectionDrop
                    OfferDiffBucket.Unaccounted in unnamed -> Unaccounted
                    OfferDiffBucket.OfferedNotInForge in unnamed -> OverOffer
                    // Every state has four of each basic land and two Wastes, so an inactive play points at an
                    // affordability check or a cost the board cannot meet, such as snow mana or a large X.
                    OfferDiffBucket.OfferedInactive in buckets -> InactiveAffordability
                    result.extraPlays.isNotEmpty() -> Agrees
                    else -> NoSignal
                }
            }
        }
    }

    private fun run(
        card: String,
        zone: ZoneType,
    ): ZoneResult =
        inState(
            card,
            zone,
            offerDiff = true,
            failed = { error -> ZoneResult(card, zone, emptyList(), emptyList(), error = error, notPlaceable = error == null) },
        ) { harness, player, placed ->
            val extra =
                cardPlays(player, placed, zone)
                    .filter { !isBasePlay(it) }
                    .map { describe(it) }
                    .distinct()
            val snapshot = harness.bridge.offerDiffDiagnostics.snapshot()
            // One state publishes one window; any other count means the state did not run as built.
            check(snapshot.windows == 1) { "compared ${snapshot.windows} windows, expected 1" }
            val (own, baseline) = snapshot.findings.partition { it.key.card == placed.name && it.key.zone == zone.name }
            ZoneResult(card, zone, extra, own, baseline, snapshot.failures)
        }

    /**
     * Builds the state for [card] in [zone] and runs [block] on its priority window. [failed] gets the
     * error when the state threw, or null when the card is not in the zone at the window.
     */
    internal fun <T> inState(
        card: String,
        zone: ZoneType,
        offerDiff: Boolean,
        extraBattlefield: List<String> = emptyList(),
        failed: (String?) -> T,
        block: (MatchFlowHarness, Player, Card) -> T,
    ): T {
        val harness =
            MatchFlowHarness(
                seed = SEED,
                validating = false,
                cardRepositoryOverride = cardRepository,
                responseMode = HeadlessResponseMode.PolicyVisible,
                engineSettings =
                    MatchFlowHarness.headlessEngineSettings().let { it.copy(dev = it.dev.copy(offerDiff = offerDiff)) },
            )
        return try {
            harness.connect(puzzleText = puzzle(card, zone, startingCounters(card), extraBattlefield))
            val player = checkNotNull(harness.bridge.getPlayer(SeatId(1))) { "no seat-1 player" }
            val placed = placedCard(player, zone, card) ?: return failed(null)
            block(harness, player, placed)
        } catch (error: VirtualMachineError) {
            throw error
        } catch (ex: Throwable) {
            // A card that breaks Forge is one errored state; the rest of the pool still runs.
            failed("${ex::class.simpleName}: ${ex.message?.take(ERROR_LENGTH)}")
        } finally {
            runCatching { harness.shutdown() }
        }
    }

    /** Forge's plays for [placed] in [zone], from the whole board's enumeration. */
    private fun cardPlays(
        player: Player,
        placed: Card,
        zone: ZoneType,
    ): List<SpellAbility> =
        NonInteractiveScope
            .bestEffort { OfferDiff.forgeEnumeration(player.game, player) }
            .filter { it.hostCard.name == placed.name && it.hostCard.zone?.zoneType == zone }

    /** Result of the affordability mode for one card in one zone. */
    data class AffordabilityResult(
        val card: String,
        val zone: ZoneType,
        /** Plays of the card that were compared on every mana base. */
        val plays: Int,
        val disagreements: List<AffordabilityDisagreement>,
        val error: String? = null,
        val notPlaceable: Boolean = false,
    )

    /** One play whose two mana estimates disagree on [bases], named as in [MANA_BASES]. */
    data class AffordabilityDisagreement(
        val direction: Disagreement,
        val play: String,
        val bases: List<String>,
    )

    enum class Disagreement {
        /** The exact estimate fails and the bound passes: the play is offered and its payment fails. */
        BoundOnly,

        /** The exact estimate pays and the bound refuses: the bound is not an upper bound here. */
        ExactOnly,

        /** The play was offered as unsure, but a check threw or the bound failed too. */
        ProbeError,
    }

    /**
     * A mana base: the fixture sources left untapped and the player's life. The card under test
     * stays untapped on every base, so its own mana abilities count in both estimates.
     */
    internal data class ManaBase(
        val name: String,
        val untapped: (Card) -> Boolean,
        val life: Int,
    )

    /**
     * Affordability mode: on each of [MANA_BASES], compares [ActionAvailability]'s exact payment
     * estimate with [ManaAffordabilityBound] for every play Forge enumerates for the card. The
     * state carries [AFFORDABILITY_FIXTURES] beside the usual board. A base is made by tapping the
     * other fixture mana sources and setting life, so one game serves every base.
     */
    fun runAffordability(
        cards: List<String>,
        onResult: (AffordabilityResult) -> Unit = {},
    ): List<AffordabilityResult> {
        GameBootstrap.initializeCardDatabase(quiet = true)
        return cards.flatMap { card ->
            zonesFor(card).map { zone -> affordability(card, zone).also(onResult) }
        }
    }

    private fun affordability(
        card: String,
        zone: ZoneType,
    ): AffordabilityResult =
        inState(
            card,
            zone,
            offerDiff = false,
            extraBattlefield = AFFORDABILITY_FIXTURES,
            failed = { error -> AffordabilityResult(card, zone, 0, emptyList(), error, notPlaceable = error == null) },
        ) { _, player, placed ->
            val plays = cardPlays(player, placed, zone).filter { !it.isManaAbility && !it.isLandAbility }
            val sources =
                player.getCardsIn(ZoneType.Battlefield).filter { it !== placed && !it.isTapped && it.manaAbilities.isNotEmpty() }
            val startingLife = player.life
            val found = mutableMapOf<Pair<Disagreement, String>, MutableList<String>>()
            try {
                for (base in MANA_BASES) {
                    sources.forEach { it.setTapped(!base.untapped(it)) }
                    // Life changes through Forge's own life loss, as the puzzle loader sets it; no priority
                    // passes, so a trigger it causes never resolves.
                    if (player.life != base.life) player.setLife(base.life, null)
                    for (sa in plays) {
                        val direction = compare(sa, player) ?: continue
                        found.getOrPut(direction to describe(sa).take(PLAY_LENGTH)) { mutableListOf() } += base.name
                    }
                }
            } finally {
                sources.forEach { it.setTapped(false) }
                if (player.life != startingLife) player.setLife(startingLife, null)
            }
            AffordabilityResult(
                card,
                zone,
                plays.size,
                found.map { (key, bases) -> AffordabilityDisagreement(key.first, key.second, bases) },
            )
        }

    /**
     * How [sa]'s two mana estimates disagree on the board as it stands, or null when they agree.
     * [Affordability.Unsure] also stands for a probe that threw, so an unsure play is [Disagreement.BoundOnly]
     * only when the play's checks ran, the exact estimate returned false and the bound passed.
     */
    private fun compare(
        sa: SpellAbility,
        player: Player,
    ): Disagreement? {
        fun probe(check: () -> Boolean): Boolean? = runCatching { NonInteractiveScope.bestEffort(check) }.getOrNull()
        return when (ActionAvailability.affordability(sa, player)) {
            Affordability.Unaffordable -> null
            Affordability.Unsure -> {
                val checksRan = probe { sa.canPlay() } != null && probe { ActionAvailability.hasLegalTargetsAndModes(sa) } != null
                val exact = probe { ActionAvailability.canPayMana(sa, player) }
                val bound = probe { ManaAffordabilityBound.allows(sa, player) }
                if (checksRan && exact == false && bound == true) Disagreement.BoundOnly else Disagreement.ProbeError
            }
            // An affordable verdict means the exact estimate paid.
            Affordability.Affordable ->
                Disagreement.ExactOnly.takeIf { probe { ManaAffordabilityBound.allows(sa, player) } == false }
        }
    }

    fun runAll(
        cards: List<String>,
        onResult: (ZoneResult) -> Unit = {},
    ): List<ZoneResult> {
        GameBootstrap.initializeCardDatabase(quiet = true)
        return cards.flatMap { card ->
            zonesFor(card).map { zone -> run(card, zone).also(onResult) }
        }
    }

    /** The zones of this run that [card] can occupy. */
    internal fun zonesFor(card: String): List<ZoneType> = zones.filter { canOccupy(card, it) }

    /**
     * An instant or sorcery is never on the battlefield, and only a card that can
     * be a commander starts in the command zone. An unknown name is kept so it
     * reports an error. The front face decides, so a modal double-faced card
     * with an instant or sorcery front never covers its permanent back face on
     * the battlefield.
     */
    internal fun canOccupy(
        card: String,
        zone: ZoneType,
    ): Boolean {
        val rules =
            StaticData
                .instance()
                .commonCards
                .getCard(card)
                ?.rules ?: return true
        return when (zone) {
            ZoneType.Battlefield -> rules.type.isPermanent
            ZoneType.Command -> rules.canBeCommander()
            else -> true
        }
    }

    /**
     * The ordinary cast and land play from hand, and a commander's ordinary cast
     * from the command zone, are what every card has; none is coverage.
     */
    private fun isBasePlay(sa: SpellAbility): Boolean {
        val ordinarySpell = sa.isSpell && sa.alternativeCost == null && sa.isBasicSpell
        return when {
            sa.hostCard.isInZone(ZoneType.Hand) -> sa.isLandAbility || (ordinarySpell && sa.mayPlay == null)
            sa.hostCard.isInZone(ZoneType.Command) -> ordinarySpell
            else -> false
        }
    }

    /**
     * Counters a permanent needs to survive on the battlefield: loyalty for a
     * planeswalker, defense for a battle, and +1/+1 counters for a creature with
     * zero toughness.
     */
    internal fun startingCounters(card: String): Map<String, Int> {
        val rules =
            StaticData
                .instance()
                .commonCards
                .getCard(card)
                ?.rules ?: return emptyMap()
        val type = rules.type
        return listOfNotNull(
            "LOYALTY".takeIf { type.isPlaneswalker },
            "DEFENSE".takeIf { type.isBattle },
            "P1P1".takeIf { type.isCreature && rules.mainPart.toughness == "0" },
        ).associateWith { SURVIVAL_COUNTERS }
    }

    internal fun describe(sa: SpellAbility): String {
        val variant = sa.alternativeCost?.name ?: sa.api?.name ?: OfferDiff.kindOf(sa).name
        val label = "${OfferDiff.kindOf(sa).name}:$variant ${sa.payCosts?.toSimpleString().orEmpty()}".trim()
        // The description keeps two abilities with the same API and cost apart.
        return sa.description?.takeIf { it.isNotBlank() }?.let { "$label ($it)" } ?: label
    }

    companion object {
        /**
         * The card named [name] in [player]'s [zone], or null when the puzzle placed it
         * and it left before the window. [name] may be one face's name: Forge names a
         * split card or a Room by both faces. The puzzle loader skips names Forge does
         * not know, which fails here; fixture cards never share a pool card's name.
         */
        internal fun placedCard(
            player: Player,
            zone: ZoneType,
            name: String,
        ): Card? =
            player.getZone(zone).cards.firstOrNull { it.isNamed(name) } ?: run {
                check(StaticData.instance().commonCards.getCard(name) != null) { "card unknown to Forge" }
                null
            }

        /** True when [name] is the card's name or one of its faces' names. */
        internal fun Card.isNamed(name: String): Boolean = this.name == name || states.any { getState(it)?.name == name }

        val DEFAULT_ZONES = listOf(ZoneType.Hand, ZoneType.Battlefield, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Command)
        private const val SEED = 7L
        private const val ERROR_LENGTH = 200
        private val LANDS =
            listOf("Plains", "Island", "Swamp", "Mountain", "Forest").flatMap { land -> List(LANDS_PER_COLOUR) { land } } +
                List(2) { "Wastes" }
        private const val LANDS_PER_COLOUR = 4
        private const val SURVIVAL_COUNTERS = 5
        private const val PLAY_LENGTH = 90
        private const val HUMAN_LIFE = 40
        private const val LOW_LIFE = 1

        /** Battlefield fixtures the affordability mode adds: a source of any one colour. */
        private val AFFORDABILITY_FIXTURES = listOf("Gilded Lotus")

        /**
         * Every fixture source, each kind of source alone, and every source but one kind, at the
         * board's life and at 1 life. A kind alone or missing finds colour, colourless, snow and
         * spending-restriction holes; 1 life finds symbols the bound pays with life the player
         * cannot pay.
         */
        internal val MANA_BASES: List<ManaBase> =
            listOf(HUMAN_LIFE, LOW_LIFE).flatMap { life ->
                val suffix = if (life == LOW_LIFE) "@$LOW_LIFE" else ""
                val kinds = listOf("Plains", "Island", "Swamp", "Mountain", "Forest", "Wastes") + AFFORDABILITY_FIXTURES
                listOf(ManaBase("all$suffix", { true }, life)) +
                    kinds.map { kind -> ManaBase("$kind$suffix", { it.name == kind }, life) } +
                    kinds.map { kind -> ManaBase("no $kind$suffix", { it.name != kind }, life) }
            }

        /** Same-role stand-ins for fixture cards, used when the tested card shares a fixture's name. */
        private val STAND_INS =
            mapOf(
                "Grizzly Bears" to "Runeclaw Bear",
                "Memnite" to "Ornithopter",
                "Shock" to "Lightning Bolt",
                "Plains" to "Snow-Covered Plains",
                "Island" to "Snow-Covered Island",
                "Swamp" to "Snow-Covered Swamp",
                "Mountain" to "Snow-Covered Mountain",
                "Forest" to "Snow-Covered Forest",
                "Wastes" to "Snow-Covered Wastes",
            )

        internal fun puzzle(
            card: String,
            zone: ZoneType,
            counters: Map<String, Int> = emptyMap(),
            extraBattlefield: List<String> = emptyList(),
        ): String {
            fun with(target: ZoneType): List<String> {
                if (zone != target) return emptyList()
                val tags =
                    listOfNotNull(
                        "IsCommander".takeIf { target == ZoneType.Command },
                        counters
                            .takeIf { target == ZoneType.Battlefield && it.isNotEmpty() }
                            ?.let { c -> "Counters:" + c.entries.joinToString(",") { "${it.key}=${it.value}" } },
                    )
                return listOf((listOf(card) + tags).joinToString("|"))
            }

            // The card may carry puzzle modifiers after its name; a fixture of the same name steps aside.
            val name = card.substringBefore('|')

            fun fixtures(vararg names: String) = names.map { if (it == name) STAND_INS[it] ?: it else it }

            val lands = LANDS.map { if (it == name) STAND_INS[it] ?: it else it }
            val hand = with(ZoneType.Hand) + fixtures("Grizzly Bears", "Island", "Mountain")
            val battlefield = with(ZoneType.Battlefield) + fixtures("Grizzly Bears", "Memnite") + lands + extraBattlefield
            val graveyard = with(ZoneType.Graveyard) + fixtures("Grizzly Bears", "Shock")
            val exile = with(ZoneType.Exile).takeIf { it.isNotEmpty() }?.let { "humanexile=${it.joinToString(";")}" }.orEmpty()
            val command = with(ZoneType.Command).takeIf { it.isNotEmpty() }?.let { "humancommand=${it.joinToString(";")}" }.orEmpty()
            return """
                [metadata]
                Name:Offer diff
                Goal:Survive
                Turns:1
                Difficulty:Easy

                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=$HUMAN_LIFE
                AILife=40
                humanhand=${hand.joinToString(";")}
                humanbattlefield=${battlefield.joinToString(";")}
                humangraveyard=${graveyard.joinToString(";")}
                $exile
                $command
                humanlibrary=Island;Island;Island;Island;Island
                aibattlefield=${fixtures("Grizzly Bears").single()}
                ailibrary=Island;Island;Island;Island;Island
                """.trimIndent()
        }
    }
}

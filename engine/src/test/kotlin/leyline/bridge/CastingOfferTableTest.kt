package leyline.bridge

import forge.game.card.Card
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.bridge.handoff.ActionResponseKey
import leyline.bridge.handoff.forgeAbility
import leyline.game.mapping.ActionMapper
import leyline.game.snapshot.SnapshotCapture
import leyline.testkit.BoardTest
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType

private data class CastingRow(
    val card: String,
    val lands: List<String>,
    val experiments: List<CastingExperiment>,
    val zone: ZoneType = ZoneType.Hand,
)

private data class CastingExperiment(
    val label: String,
    val active: Int,
    val support: String? = null,
    val forbid: String? = null,
    val named: String? = null,
    val landDropUsed: Boolean = false,
    val funded: Boolean = true,
    val markedOnly: Boolean = false,
    val omittedPayments: Int = 0,
)

class CastingOfferTableTest :
    BoardTest({
        val basicLands = List(4) { "Mountain" } + List(4) { "Plains" } + List(4) { "Island" } + List(4) { "Swamp" }
        val rows =
            listOf(
                CastingRow(
                    "Shock",
                    basicLands,
                    listOf(
                        CastingExperiment("printed", 1),
                        CastingExperiment("unaffordable", 0, funded = false),
                        CastingExperiment("free", 2, support = "Omniscience"),
                        CastingExperiment("discard", 2, support = "Dream Halls"),
                        CastingExperiment("forbidden", 0, forbid = "Meddling Mage", named = "Shock"),
                    ),
                ),
                CastingRow(
                    "Exalted Angel",
                    List(6) { "Plains" },
                    listOf(
                        CastingExperiment("printed and morph", 2),
                        CastingExperiment("morph only", 1, forbid = "Meddling Mage", named = "Exalted Angel", markedOnly = true),
                    ),
                ),
                CastingRow(
                    "Rust Goliath",
                    List(10) { "Forest" },
                    listOf(
                        CastingExperiment("printed and prototype", 2),
                        CastingExperiment("prototype only", 1, forbid = "Void Winnower", markedOnly = true),
                    ),
                ),
                CastingRow(
                    "Alive // Well",
                    List(4) { "Forest" } + "Plains",
                    listOf(
                        CastingExperiment("hand, with Fuse", 3),
                        CastingExperiment("printed and free with Fuse", 6, support = "Omniscience"),
                        CastingExperiment("printed and discard with Fuse", 6, support = "Dream Halls"),
                    ),
                ),
                CastingRow(
                    "Alive // Well",
                    List(4) { "Forest" } + "Plains",
                    listOf(
                        CastingExperiment("graveyard without permission", 0),
                        CastingExperiment("graveyard permission, without Fuse", 2, support = "Kess, Dissident Mage"),
                    ),
                    zone = ZoneType.Graveyard,
                ),
                CastingRow(
                    "Bonecrusher Giant",
                    basicLands,
                    listOf(
                        CastingExperiment("printed Adventure", 2),
                        CastingExperiment("free Adventure", 3, support = "Omniscience", omittedPayments = 1),
                        CastingExperiment(
                            "Adventure survives permanent face prohibition",
                            1,
                            forbid = "Meddling Mage",
                            named = "Bonecrusher Giant",
                        ),
                    ),
                ),
                CastingRow(
                    "Bonecrusher Giant",
                    basicLands,
                    listOf(
                        CastingExperiment("graveyard without permission", 0),
                        CastingExperiment("graveyard Adventure permission", 1, support = "Kess, Dissident Mage"),
                    ),
                    zone = ZoneType.Graveyard,
                ),
                CastingRow(
                    "Riling Dawnbreaker",
                    basicLands,
                    listOf(
                        CastingExperiment("printed Omen", 2),
                        CastingExperiment("free Omen", 3, support = "Omniscience", omittedPayments = 1),
                        CastingExperiment(
                            "Omen survives permanent face prohibition",
                            1,
                            forbid = "Meddling Mage",
                            named = "Riling Dawnbreaker",
                        ),
                    ),
                ),
                CastingRow(
                    "Riling Dawnbreaker",
                    basicLands,
                    listOf(
                        CastingExperiment("graveyard without permission", 0),
                        CastingExperiment("graveyard Omen permission", 1, support = "Kess, Dissident Mage"),
                    ),
                    zone = ZoneType.Graveyard,
                ),
                CastingRow(
                    "Bottomless Pool // Locker Room",
                    basicLands,
                    listOf(
                        CastingExperiment("printed doors", 2),
                        CastingExperiment("free doors", 2, support = "Omniscience", omittedPayments = 2),
                    ),
                ),
                CastingRow(
                    "Umara Wizard",
                    basicLands,
                    listOf(
                        CastingExperiment("one land play", 2),
                        CastingExperiment("one land play with free-cast grant", 3, support = "Omniscience"),
                        CastingExperiment("land drop used", 1, landDropUsed = true),
                    ),
                ),
                CastingRow(
                    "Valki, God of Lies",
                    basicLands,
                    listOf(
                        CastingExperiment("printed back spell", 2),
                        CastingExperiment("free-cast grant with back spell", 3, support = "Omniscience", omittedPayments = 1),
                    ),
                ),
                CastingRow(
                    "Think Twice",
                    basicLands,
                    listOf(CastingExperiment("printed flashback without a grant", 1)),
                    zone = ZoneType.Graveyard,
                ),
            )
        for (row in rows) {
            for (experiment in row.experiments) {
                test("${row.card}: ${experiment.label}") {
                    lateinit var card: Card
                    val board =
                        startWithBoard { _, human, opponent ->
                            card = addCard(row.card, human, row.zone)
                            if (experiment.funded) row.lands.forEach { addCard(it, human, ZoneType.Battlefield) }
                            addCard("Grizzly Bears", opponent, ZoneType.Battlefield)
                            experiment.support?.let { addCard(it, human, ZoneType.Battlefield) }
                            experiment.forbid?.let { name ->
                                val permanent = addCard(name, opponent, ZoneType.Battlefield)
                                experiment.named?.let(permanent::addNamedCard)
                            }
                            if (experiment.support == "Dream Halls") {
                                for (pitch in listOf("Raging Goblin", "Llanowar Elves", "Savannah Lions")) {
                                    addCard(pitch, human, ZoneType.Hand)
                                }
                            }
                            if (experiment.landDropUsed) human.setLandsPlayedThisTurn(1)
                        }
                    board.game.action.checkStaticAbilities()
                    val candidates = PriorityActionCandidates.query(board.game, board.human)
                    val iid = board.bridge.instanceId(card)
                    val projection =
                        ActionMapper.buildProjectionFromSnapshot(
                            1,
                            SnapshotCapture.run(board.game, board.bridge, "test", 0),
                            board.bridge,
                            candidates,
                            accountCandidates = true,
                        )
                    val active = projection.offers.filter { it.action.instanceId == iid }
                    val inactive = projection.actions.inactiveActionsList.filter { it.instanceId == iid }
                    val catalog = board.bridge.cardRepository
                    val outcomes = checkNotNull(projection.accounting).outcomes.filter { it.first.hostCard.id == card.id }
                    val bindings = active.map { it.action.summary(catalog::findNameByGrpId) to it.forgeAbility()?.faceAndCost() }
                    val summary =
                        buildString {
                            append("Forge: ${outcomes.map { (ability, outcome) -> "${ability.faceAndCost()}=$outcome" }}")
                            append("; active: $bindings")
                            append("; inactive: ${inactive.map { it.summary(catalog::findNameByGrpId) }}")
                        }
                    println("CASTING\t${row.card}\t${experiment.label}\t$summary")
                    withClue(summary) {
                        assertSoftly {
                            active.size shouldBe experiment.active
                            active.map { ActionResponseKey.from(it.action) }.distinct().size shouldBe active.size
                            outcomes.filter { it.second is OfferAccounting.Outcome.Unaccounted }.shouldBeEmpty()
                            outcomes.count {
                                it.second == OfferAccounting.Outcome.Suppressed(OfferSuppression.DedicatedFacePayment)
                            } shouldBe experiment.omittedPayments
                            if (experiment.markedOnly) active.count { it.action.alternativeGrpId != 0 } shouldBe 1
                            if (!experiment.funded) inactive.count { it.actionType == ActionType.Cast } shouldBe 1
                            if (experiment.omittedPayments > 0) {
                                active.filter { it.action.actionType != ActionType.Cast }.forEach {
                                    it.action.manaCostCount shouldBe 0
                                    it.action.alternativeGrpId shouldBe 0
                                    if (it.action.actionType == ActionType.CastMdfc) {
                                        it.action.sourceId shouldBe iid
                                        it.action.abilityGrpId shouldBeGreaterThan 0
                                    } else {
                                        it.action.sourceId shouldBe 0
                                        it.action.abilityGrpId shouldBe 0
                                    }
                                }
                            }
                            if (experiment.label == "graveyard Omen permission") {
                                val offer = active.single()
                                offer.action.actionType shouldBe ActionType.CastOmen
                                offer.forgeAbility()?.isOmen shouldBe true
                                offer.action.manaCostList.sumOf { it.count } shouldBe 2
                            }
                            if (experiment.label == "graveyard permission, without Fuse") {
                                active.map { catalog.findNameByGrpId(it.action.grpId) }.shouldContainExactlyInAnyOrder("Alive", "Well")
                            }
                            if (row.card == "Umara Wizard") {
                                (active.map { it.action } + inactive).count { it.actionType == ActionType.CastMdfc } shouldBe 0
                            }
                        }
                    }
                }
            }
        }
    })

private fun SpellAbility.faceAndCost(): String =
    "$cardStateName:${cardState?.name ?: hostCard.name}" +
        ":${payCosts?.toSimpleString()?.replace('\n', ' ') ?: "-"}:${alternativeCost ?: "-"}:" +
        (mayPlay?.hostCard?.name ?: "-")

private fun Action.summary(name: (Int) -> String?): String =
    "$actionType:${name(grpId) ?: grpId}:${manaCostList.sumOf { it.count }}" +
        ":alt=$alternativeGrpId:ability=$abilityGrpId:source=$sourceId"

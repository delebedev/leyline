package leyline.session.identity

import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.types.SeatId
import leyline.game.data.CardData
import leyline.game.data.CardRepository
import leyline.game.data.ForgeCardRepository
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.allGameObjects
import leyline.testkit.annotationsOfType
import leyline.testkit.detailString
import leyline.testkit.persistentAnnotationsOfType
import leyline.testkit.promptOptionGaps
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.IdType

/**
 * The card catalog has no row for the ability or card a prompt names. The player still gets a
 * prompt whose answer reaches the engine, the message names no row, and the session records the gap.
 */
class MissingAbilityLabelTest :
    SessionTest({
        session(
            "crew without an ability row still asks for its tap cost",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Brute Suit;Centaur Courser
                humanlibrary=Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            allowPromptOptionGaps = true,
        ) {
            forgetAbilityRows()
            val suit = human.battlefield.card("Brute Suit")
            val courser = human.battlefield.card("Centaur Courser")
            val courserIid = human.battlefield.iid(courser)
            val asked = after { activateAbility("Brute Suit").shouldBeTrue() }
            val payment = asked.expectOnePayCostsReq()
            assertSoftly {
                payment.effectCostReq.costSelection.idsList shouldContain courserIid
                payment.effectCostReq.costSelection.minSel shouldBe 1
                asked.messages.abilityRows() shouldBe listOf(0)
                recordedGaps() shouldBe listOf("MissingLabel")
                bridge.promptOptionGaps().map { it.promptType to it.semantic } shouldBe
                    listOf("choose_cards" to PromptSemantic.TapPaymentCost)
            }
            respondToEffectCost(listOf(courserIid))
            passUntil(maxPasses = 4) { suit.isCreature }.shouldBeTrue()
            assertSoftly {
                courser.isTapped.shouldBeTrue()
                isGameOver() shouldBe false
            }
        }

        session(
            "crew with its ability row names it and records no gap",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Brute Suit;Centaur Courser
                humanlibrary=Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val offered = bridge.cardRepository.findByGrpId(checkNotNull(bridge.cardRepository.findGrpIdByName("Brute Suit")))
            val asked = after { activateAbility("Brute Suit").shouldBeTrue() }
            asked.expectOnePayCostsReq()
            assertSoftly {
                checkNotNull(offered).abilityIds.map { it.first } shouldContain asked.messages.abilityRows().single()
                recordedGaps().shouldBeEmpty()
            }
        }

        session(
            "a resolving trigger without an ability row still asks for its tap cost",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Shock
                humanbattlefield=Mountain;Raff, Weatherlight Stalwart;Centaur Courser
                humanlibrary=Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            allowPromptOptionGaps = true,
        ) {
            forgetAbilityRows()
            val raff = human.battlefield.card("Raff, Weatherlight Stalwart")
            val courser = human.battlefield.card("Centaur Courser")
            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(2))
            passUntil(maxPasses = 10) { allMessages.any { it.hasPayCostsReq() } }.shouldBeTrue()
            recordedGaps() shouldBe listOf("MissingLabel")
            respondToEffectCost(listOf(raff, courser).map { human.battlefield.iid(it) })
            passUntil(maxPasses = 10) { human.getZone(ZoneType.Hand).size() == 1 }.shouldBeTrue()
            assertSoftly {
                raff.isTapped.shouldBeTrue()
                courser.isTapped.shouldBeTrue()
            }
        }

        session(
            "a counter payment without an ability row is still asked",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                removesummoningsickness=true
                humanbattlefield=Hopeful Initiate|Counters:P1P1=1;Hopeful Initiate|Counters:P1P1=1;Plains;Plains;Plains
                humanlibrary=Plains;Plains;Plains
                aibattlefield=Sol Ring
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            turns = 3,
            allowPromptOptionGaps = true,
        ) {
            forgetAbilityRows()
            val sources = human.getZone(ZoneType.Battlefield).cards.filter { it.name == "Hopeful Initiate" }
            val sourceIids = sources.map { human.battlefield.iid(it) }
            activateAbility("Hopeful Initiate").shouldBeTrue()
            passUntil(maxPasses = 20) { allMessages.any { it.hasSelectTargetsReq() } }.shouldBeTrue()
            selectTargets(listOf(ai.battlefield.iid("Sol Ring")))
            passUntil(maxPasses = 20) { allMessages.any { it.hasPayCostsReq() } }.shouldBeTrue()
            recordedGaps() shouldBe listOf("MissingLabel")
            respondToGatherCounters(sourceIids.map { it to 1 })
            passUntil(maxPasses = 20) { ai.getZone(ZoneType.Graveyard).cards.any { it.name == "Sol Ring" } }.shouldBeTrue()
            sources.sumOf { it.getCounters(CounterEnumType.P1P1) } shouldBe 0
        }

        for ((missing, catalog) in listOf(
            "any" to CatalogWithout(rowless = setOf(LOST_MINE)),
            "all their" to CatalogWithout(shortened = setOf(LOST_MINE)),
        )) {
            session(
                "dungeon rooms without $missing ability rows are offered by name",
                puzzleFile = "data/puzzles/venture-lost-mine.pzl",
                cardRepository = { catalog },
                allowPromptOptionGaps = true,
            ) {
                castSpellUntilSelectNReq("Acererak the Archlich")
                chooseDungeon(LOST_MINE)
                finishRoom()
                val room = castSpellUntilSelectNReq("Acererak the Archlich")
                assertSoftly {
                    room.idType shouldBe IdType.PromptParameterIndex
                    lastNamedOptions() shouldBe listOf("Goblin Lair", "Mine Tunnels")
                    recordedGaps() shouldBe listOf("MissingLabel")
                }
                respondToSelectN(listOf(room.idsList[0]))
                passUntilResolved()
                assertSoftly {
                    human.battlefield.card("Goblin Token").name shouldBe "Goblin Token"
                    allMessages
                        .persistentAnnotationsOfType(AnnotationType.DungeonStatus)
                        .last()
                        .detailString("CurrentRoom") shouldBe "nil"
                }
            }
        }

        session(
            "dungeons without a card identity are offered by name",
            puzzleFile = "data/puzzles/venture-lost-mine.pzl",
            cardRepository = { CatalogWithout(unnamed = setOf(LOST_MINE)) },
            allowPromptOptionGaps = true,
        ) {
            val dungeon = castSpellUntilSelectNReq("Acererak the Archlich")
            val options = lastNamedOptions()
            assertSoftly {
                dungeon.idType shouldBe IdType.PromptParameterIndex
                options shouldContain LOST_MINE
                recordedGaps() shouldBe listOf("MissingLabel")
            }
            respondToSelectN(listOf(dungeon.idsList[options.indexOf(LOST_MINE)]))
            finishRoom()
            assertSoftly {
                human
                    .getZone(ZoneType.Command)
                    .cards
                    .map { it.name } shouldContain LOST_MINE
                isGameOver() shouldBe false
            }
        }

        session(
            "a renamed copy without a card identity still offers the copied card's modes",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                removesummoningsickness=true
                humanbattlefield=Irma, Part-Time Mutant;Galadriel, Gift-Giver
                humanlibrary=Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            cardRepository = { CatalogWithout(unnamed = setOf(IRMA)) },
            allowPromptOptionGaps = true,
        ) {
            val irma = human.battlefield.card(IRMA)
            passUntil(maxPasses = 8) {
                if (pendingPrompt()?.hasSelectTargetsReq() == true) {
                    selectTargets(listOf(human.battlefield.iid("Galadriel, Gift-Giver")))
                }
                pendingPrompt()?.hasDeclareAttackersReq() == true
            }.shouldBeTrue()
            irma.netPower shouldBe 5
            val asked = after { declareAttackers(listOf(human.battlefield.iid(irma))) }
            val modes =
                allMessages
                    .last { it.hasCastingTimeOptionsReq() }
                    .castingTimeOptionsReq.castingTimeOptionReqList
                    .single()
                    .modalReq.modalOptionsList
            assertSoftly {
                modes.size shouldBe 3
                modes.none { it.grpId == 0 }.shouldBeTrue()
                asked.messages
                    .allGameObjects()
                    .filter { it.type == GameObjectType.Ability }
                    .map { it.objectSourceGrpId }
                    .distinct() shouldBe listOf(0)
                recordedGaps() shouldBe listOf("MissingLabel")
            }
            val answered = after { respondModalChoice(listOf(modes[2].grpId)) }
            answered.messages
                .allGameObjects()
                .filter { it.type == GameObjectType.Ability }
                .map { it.grpId to it.objectSourceGrpId }
                .distinct() shouldBe listOf(0 to 0)
            passUntil(maxPasses = 10) { human.getZone(ZoneType.Battlefield).cards.any { it.name == "Food Token" } }.shouldBeTrue()
        }

        for (pays in listOf(true, false)) {
            session(
                "a land back face without a catalog row still asks for its life payment, answered ${if (pays) "yes" else "no"}",
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=Shatterskull Smashing
                    humanlibrary=Forest;Forest;Forest
                    ailibrary=Mountain;Mountain;Mountain
                    """.trimIndent(),
                cardRepository = { CatalogWithout(unnamed = setOf(HAMMER_PASS)) },
                allowPromptOptionGaps = true,
            ) {
                val play =
                    allMessages
                        .last { it.hasActionsAvailableReq() }
                        .actionsAvailableReq.actionsList
                        .single { it.actionType == ActionType.PlayMdfc }
                holdNextOptionalAction()
                submitAction(play)
                val prompt = allMessages.last { it.hasOptionalActionMessage() }
                assertSoftly {
                    prompt.prompt.promptId shouldBe PromptIds.OPTIONAL_PAY_3_LIFE
                    allMessages.persistentAnnotationsOfType(checkNotNull(AnnotationType.forNumber(62))).shouldBeEmpty()
                    recordedGaps() shouldBe listOf("MissingLabel")
                }
                respondToOptionalAction(pays)
                assertSoftly {
                    human.battlefield.card(HAMMER_PASS).isTapped shouldBe !pays
                    human.life shouldBe if (pays) 17 else 20
                    allMessages.annotationsOfType(AnnotationType.ModifiedLife).map { it.affectorId } shouldBe
                        if (pays) listOf(human.battlefield.iid(HAMMER_PASS)) else emptyList()
                }
            }
        }
    })

private const val LOST_MINE = "Lost Mine of Phandelver"
private const val IRMA = "Irma, Part-Time Mutant"
private const val HAMMER_PASS = "Shatterskull, the Hammer Pass"

/**
 * The Forge catalog without the card data of the [rowless] cards, without the last ability row of
 * the [shortened] ones, and without an identity for the [unnamed] ones.
 */
private class CatalogWithout(
    private val rowless: Set<String> = emptySet(),
    private val shortened: Set<String> = emptySet(),
    private val unnamed: Set<String> = emptySet(),
    private val catalog: CardRepository = ForgeCardRepository.open(),
) : CardRepository by catalog {
    override fun findByGrpId(grpId: Int): CardData? {
        val data = catalog.findByGrpId(grpId) ?: return null
        return when (catalog.findNameByGrpId(grpId)) {
            in rowless -> null
            in shortened ->
                data.copy(
                    abilityIds = data.abilityIds.dropLast(1),
                    abilityKinds = data.abilityKinds.dropLast(1),
                    abilityCategories = data.abilityCategories.dropLast(1),
                )
            else -> data
        }
    }

    override fun findGrpIdByName(name: String): Int? = if (name in unnamed) null else catalog.findGrpIdByName(name)

    override fun findGrpIdByNameAnyFace(name: String): Int? = if (name in unnamed) null else catalog.findGrpIdByNameAnyFace(name)

    override fun findTokenGrpIdByScript(script: String): Int? =
        catalog.findTokenGrpIdByScript(script)?.takeUnless { catalog.findNameByGrpId(it) in unnamed }
}

/** Every ability a prompt of the player names from now on has no catalog row. */
private fun MatchFlowHarness.forgetAbilityRows() {
    bridge.promptBridge(SeatId(1)).abilityIdentityResolver = { null }
}

private fun MatchFlowHarness.recordedGaps(): List<String> = bridge.promptOptionGaps().map { it.gap.name }

private fun MatchFlowHarness.chooseDungeon(name: String) {
    val request = lastSelectNReq()
    respondToSelectN(listOf(request.idsList.single { bridge.cardRepository.findNameByGrpId(it) == name }))
}

/** Resolves the first room of Lost Mine and the spell that ventured into it. */
private fun MatchFlowHarness.finishRoom() {
    passUntilResolved()
    respondToScry(emptyList(), allMessages.last { it.hasGroupReq() }.groupReq.instanceIdsList)
    passUntilResolved()
}

private fun MatchFlowHarness.lastNamedOptions(): List<String> = lastSelectNReq().prompt.parametersList.map { it.stringValue }

private fun List<GREToClientMessage>.abilityRows(): List<Int> =
    allGameObjects().filter { it.type == GameObjectType.Ability }.map { it.grpId }.distinct()

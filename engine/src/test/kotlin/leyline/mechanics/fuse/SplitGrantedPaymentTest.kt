package leyline.mechanics.fuse

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.game.mapping.ZoneIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.battlefield
import leyline.testkit.hand
import leyline.testkit.shouldHaveNoLostPlays
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

private const val SPLIT = "Wear // Tear"
private const val MAZE = "Cramped Vents|UnlockedRoom:RightSplit"
private const val HALLS = "Dream Halls"
private const val ZAFFAI = "Zaffai and the Tempests"
private const val OMNI = "Omniscience"
private const val RED = "Raging Goblin"
private const val WHITE = "Savannah Lions"
private const val ARTIFACT = "Howling Mine"
private const val ENCHANTMENT = "Glorious Anthem"

class SplitGrantedPaymentTest :
    SessionTest({
        val faces =
            listOf(
                SplitFace("Wear", 2, listOf(ARTIFACT), listOf(RED)),
                SplitFace("Tear", 1, listOf(ENCHANTMENT), listOf(WHITE)),
                SplitFace(SPLIT, 3, listOf(ARTIFACT, ENCHANTMENT), listOf(RED, WHITE)),
            )
        for (face in faces) {
            for (payLife in listOf(false, true)) {
                session(
                    "${face.name} pays its ${if (payLife) "life" else "mana"} cost under Access Maze",
                    puzzle = board(MAZE),
                    fullControl = true,
                    offerDiff = true,
                ) {
                    val row = grantRow("Access Maze")
                    checkPrices(face, listOf(0, row))
                    val offer = faceOffers(face).single { it.alternativeGrpId == if (payLife) row else 0 }
                    offer.manaCostList.sumOf { it.count } shouldBe if (payLife) 0 else face.price
                    castSplit(offer, face)
                    assertSoftly {
                        human.life shouldBe if (payLife) 20 - face.price else 20
                        spentMana() shouldBe if (payLife) 0 else face.price
                        casts("Shock").any { it.alternativeGrpId == row } shouldBe !payLife
                        checkOfferDiff()
                    }
                }
            }
            session(
                "${face.name} pays Dream Halls with a card sharing a color with the selected spell",
                puzzle = board(HALLS, discard = "$RED;$WHITE"),
                fullControl = true,
                offerDiff = true,
            ) {
                val row = grantRow(HALLS)
                checkPrices(face, listOf(0, row))
                val offer = faceOffers(face).single { it.alternativeGrpId == row }
                offer.manaCostCount shouldBe 0
                castSplit(offer, face) { payDiscard(face.discards) }
                assertSoftly {
                    human.getCardsIn(ZoneType.Graveyard).map { it.name }.filter { it != SPLIT } shouldBe face.discards.take(1)
                    human.life shouldBe 20
                    spentMana() shouldBe 0
                    checkOfferDiff()
                }
            }
        }

        session(
            "only Wear and Fuse can use Dream Halls when only red cards can be discarded",
            puzzle = board(HALLS, discard = RED),
            fullControl = true,
            offerDiff = true,
        ) {
            val row = grantRow(HALLS)
            val tear = faces.single { it.name == "Tear" }
            assertSoftly {
                checkPrices(faces.first(), listOf(0, row))
                checkPrices(tear, listOf(0))
                checkPrices(faces.last(), listOf(0, row))
                faceOffers(tear, inactive = true).map { it.alternativeGrpId } shouldBe listOf(row)
                checkOfferDiff()
            }
            castSplit(faceOffers(tear).single(), tear)
            spentMana() shouldBe 1
        }

        session(
            "without a grant each face has only its printed payment",
            puzzle = board(),
            offerDiff = true,
        ) {
            casts(SPLIT).map { bridge.cardRepository.findNameByGrpId(it.grpId) to it.alternativeGrpId } shouldContainExactlyInAnyOrder
                faces.map { it.name to 0 }
            checkOfferDiff()
        }

        for (source in listOf(null, ZAFFAI, OMNI)) {
            session(
                "Fuse settles the ${source ?: "printed"} offer with both free grants present",
                puzzle = board("$ZAFFAI;$OMNI"),
                fullControl = true,
                offerDiff = true,
            ) {
                val limitedRow = grantRow(ZAFFAI)
                val unlimitedRow = grantRow(OMNI)
                faces.forEach { checkPrices(it, listOf(0, limitedRow, unlimitedRow)) }
                val fuse = faces.last()
                val chosen = source?.let { grantRow(it) } ?: 0
                castSplit(faceOffers(fuse).single { it.alternativeGrpId == chosen }, fuse)
                val followUp = casts("Shock").map { it.alternativeGrpId }
                assertSoftly {
                    spentMana() shouldBe if (source == null) fuse.price else 0
                    (limitedRow in followUp) shouldBe (source != ZAFFAI)
                    (unlimitedRow in followUp) shouldBe true
                    checkOfferDiff()
                }
            }
        }

        for (source in listOf(null, "Access Maze", HALLS)) {
            session(
                "Fuse pays only the ${source ?: "printed"} cost with Access Maze and Dream Halls",
                puzzle = board("$MAZE;$HALLS", discard = "$RED;$WHITE;Lightning Helix"),
                fullControl = true,
            ) {
                val maze = grantRow("Access Maze")
                val halls = grantRow(HALLS)
                faces.forEach { checkPrices(it, listOf(0, maze, halls)) }
                val fuse = faces.last()
                val chosen = source?.let { grantRow(it) } ?: 0
                castSplit(faceOffers(fuse).single { it.alternativeGrpId == chosen }, fuse) {
                    if (chosen == halls) {
                        payDiscard(fuse.discards + "Lightning Helix")
                    } else {
                        val prompt = allMessages.lastOrNull { bridge.responseAcceptance.hasOutstandingPrompt(it.msgId) }
                        (prompt?.hasSelectNReq() == true || prompt?.hasPayCostsReq() == true) shouldBe false
                    }
                }
                val following = casts("Lightning Helix").map { it.alternativeGrpId }
                assertSoftly {
                    human.life shouldBe if (chosen == maze) 17 else 20
                    spentMana() shouldBe if (chosen == 0) fuse.price else 0
                    human.getCardsIn(ZoneType.Graveyard).map { it.name }.filter { it != SPLIT } shouldBe
                        if (chosen == halls) listOf(RED) else emptyList()
                    (maze in following) shouldBe (chosen != maze)
                    (halls in following) shouldBe true
                }
            }
        }
    })

private data class SplitFace(
    val name: String,
    val price: Int,
    val targets: List<String>,
    val discards: List<String>,
)

private fun board(
    grant: String? = null,
    discard: String = "Shock",
): String =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=$SPLIT;$discard;Plains
    humanbattlefield=${listOfNotNull(grant, "Mountain;Mountain;Plains;Plains").joinToString(";")}
    aibattlefield=$ARTIFACT;$ENCHANTMENT
    humanlibrary=Mountain;Mountain;Mountain
    ailibrary=Plains;Plains;Plains
    """.trimIndent()

private fun MatchFlowHarness.grantRow(source: String): Int {
    val cards = bridge.cardRepository
    val face = checkNotNull(cards.findGrpIdByNameAnyFace(source))
    return checkNotNull(cards.findByGrpId(face)).abilityIds.map { it.first }.single {
        source != "Access Maze" || cards.findAbilityLocalization(it)?.text?.contains("paying life equal to its mana value") == true
    }
}

private fun MatchFlowHarness.casts(
    spell: String,
    inactive: Boolean = false,
): List<Action> {
    val iid = human.hand.iid(spell)
    val window = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq
    return (if (inactive) window.inactiveActionsList else window.actionsList).filter {
        it.actionType == ActionType.Cast && it.instanceId == iid
    }
}

private fun MatchFlowHarness.faceOffers(
    face: SplitFace,
    inactive: Boolean = false,
): List<Action> = casts(SPLIT, inactive).filter { bridge.cardRepository.findNameByGrpId(it.grpId) == face.name }

private fun MatchFlowHarness.checkPrices(
    face: SplitFace,
    rows: List<Int>,
) {
    faceOffers(face).map { it.alternativeGrpId } shouldContainExactlyInAnyOrder rows
}

private fun MatchFlowHarness.spentMana(): Int = human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped }

private fun MatchFlowHarness.checkOfferDiff() {
    val diff = bridge.offerDiffDiagnostics.snapshot()
    diff.shouldHaveNoLostPlays()
    diff.unnamed.shouldBeEmpty()
}

private fun MatchFlowHarness.castSplit(
    offer: Action,
    face: SplitFace,
    pay: () -> Unit = {},
) {
    submitAction(
        Action
            .newBuilder()
            .setActionType(offer.actionType)
            .setInstanceId(offer.instanceId)
            .setGrpId(offer.grpId)
            .setAlternativeGrpId(offer.alternativeGrpId)
            .build(),
    )
    val targets = face.targets.map { ai.battlefield.iid(it) }.toMutableSet()
    while (targets.isNotEmpty()) {
        val prompt = allMessages.last { it.hasSelectTargetsReq() && bridge.responseAcceptance.hasOutstandingPrompt(it.msgId) }
        val picks =
            prompt.selectTargetsReq.targetsList.associate { group ->
                val chosen = group.targetsList.map { it.targetInstanceId }.single { it in targets }
                targets.remove(chosen)
                group.targetIdx to listOf(chosen)
            }
        selectTargets(picks)
    }
    pay()
    val stackCard =
        accumulator.zones
            .getValue(ZoneIds.STACK)
            .objectInstanceIdsList
            .mapNotNull(accumulator.objects::get)
            .single { it.type == GameObjectType.Card }
    stackCard.grpId shouldBe offer.grpId
    passUntilResolved()
    ai.getCardsIn(ZoneType.Graveyard).map { it.name } shouldContainExactlyInAnyOrder face.targets
}

private fun MatchFlowHarness.payDiscard(choices: List<String>) {
    val ids = choices.map { human.hand.iid(it) }
    val prompt = allMessages.last { bridge.responseAcceptance.hasOutstandingPrompt(it.msgId) }
    if (prompt.hasPayCostsReq()) {
        prompt.payCostsReq.effectCostReq.costSelection.idsList shouldContainExactlyInAnyOrder ids
        respondToEffectCost(listOf(ids.first()))
    } else {
        prompt.selectNReq.idsList shouldContainExactlyInAnyOrder ids
        respondToSelectN(listOf(ids.first()))
    }
}

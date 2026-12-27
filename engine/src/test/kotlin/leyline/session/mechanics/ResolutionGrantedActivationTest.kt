package leyline.session.mechanics

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.data.CardRepository
import leyline.game.data.ForgeCardRepository
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.performAction
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType

private const val EVERFLAME = "Everflame, Heroes' Legacy"
private const val ISAMARU = "Isamaru, Hound of Konda"
private const val KILI = "Kíli the Resourceful"

private fun catalogWithoutEverflameEquip(): CardRepository {
    val catalog = ForgeCardRepository.open()
    return object : CardRepository by catalog {
        override fun findGrantedKeywordAbilityGrpId(
            sourceGrpId: Int,
            keyword: String,
        ): Int? = if (keyword == "Equip:3") null else catalog.findGrantedKeywordAbilityGrpId(sourceGrpId, keyword)
    }
}

private fun irencragPuzzle(
    kiliOnOpponentSide: Boolean = false,
    plains: Int = 4,
) = """
    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanbattlefield=The Irencrag;${List(plains) { "Plains" }.joinToString(";")}${if (kiliOnOpponentSide) "" else ";Kíli the Resourceful"}
    ${if (kiliOnOpponentSide) "aibattlefield=Kíli the Resourceful;Sol Ring;Mox Amber" else ""}
    humanhand=$ISAMARU;Plains
    humanlibrary=Plains;Plains;Plains
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

class ResolutionGrantedActivationTest :
    SessionTest({
        for (equipCost in listOf(0, 3)) {
            session(
                "Everflame offers both equip costs and attaches when paying {$equipCost}",
                puzzle = irencragPuzzle(),
                turns = 3,
            ) {
                castSpellByName(ISAMARU).shouldBeTrue()
                passUntilResolved()

                val equips = activationOffers(EVERFLAME)
                assertEquipCosts(EVERFLAME, 3)

                submitAction(equips.single { it.price() == equipCost }.compactReply())
                selectTargets(listOf(human.battlefield.iid(ISAMARU)))
                passUntilResolved()
                assertSoftly {
                    human.battlefield.card(EVERFLAME).equipping shouldBe human.battlefield.card(ISAMARU)
                    human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped } shouldBe 1 + equipCost
                }
                if (equipCost == 0) {
                    val printed = activationOffers(EVERFLAME).single()
                    printed.price() shouldBe 3
                    submitAction(printed.compactReply())
                    selectTargets(listOf(human.battlefield.iid(KILI)))
                    passUntilResolved()
                    assertSoftly {
                        human.battlefield.card(EVERFLAME).equipping shouldBe human.battlefield.card(KILI)
                        human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped } shouldBe 4
                    }
                }
            }
        }

        val inactiveReplies =
            mapOf<String, (Action) -> Action>(
                "exact" to { action: Action -> action },
                "compact" to Action::compactReply,
                "partial key" to { action: Action ->
                    action
                        .compactReply()
                        .toBuilder()
                        .clearGrpId()
                        .build()
                },
            )
        for ((shape, reply) in inactiveReplies) {
            session(
                "Everflame refuses an inactive $shape Equip reply without consuming the active one",
                puzzle = irencragPuzzle(plains = 1),
            ) {
                castSpellByName(ISAMARU).shouldBeTrue()
                passUntilResolved()

                val free = activationOffers(EVERFLAME).single()
                val printed = activationOffers(EVERFLAME, inactive = true).single()
                assertSoftly {
                    free.price() shouldBe 0
                    printed.price() shouldBe 3
                    printed.abilityGrpId shouldBe free.abilityGrpId
                    free.abilityGrpId shouldBeGreaterThan 0
                    free.uniqueAbilityId shouldBeGreaterThan 0
                    printed.uniqueAbilityId shouldBeGreaterThan 0
                    printed.uniqueAbilityId shouldNotBe free.uniqueAbilityId
                }
                val actionBridge = bridge.actionBridge(seatId)
                val pending = checkNotNull(actionBridge.getPending())
                val prompt = latestPromptMsgId()
                val equipment = human.battlefield.card(EVERFLAME)
                val lands = human.getCardsIn(ZoneType.Battlefield).filter { it.isLand }
                val taps = lands.map { it.isTapped }
                val mana = human.manaPool.totalMana()
                send(submitWithGsId(performAction(reply(printed))))
                drainSink()

                assertSoftly {
                    actionBridge.getPending()?.actionId shouldBe pending.actionId
                    latestPromptMsgId() shouldBe prompt
                    bridge.hasPendingNonActionInteraction() shouldBe false
                    game().stack.isEmpty shouldBe true
                    lands.map { it.isTapped } shouldBe taps
                    human.manaPool.totalMana() shouldBe mana
                    equipment.equipping shouldBe null
                }

                val retry =
                    if (shape == "compact") {
                        free
                            .compactReply()
                            .toBuilder()
                            .clearUniqueAbilityId()
                            .build()
                    } else {
                        reply(free)
                    }
                submitAction(retry)
                selectTargets(listOf(human.battlefield.iid(ISAMARU)))
                passUntilResolved()
                assertSoftly {
                    equipment.equipping shouldBe human.battlefield.card(ISAMARU)
                    lands.map { it.isTapped } shouldBe taps
                    activationOffers(EVERFLAME) shouldBe emptyList()
                }
            }
        }

        session(
            "Everflame without a catalog row still offers printed equip when the opponent has Kíli",
            puzzle = irencragPuzzle(kiliOnOpponentSide = true),
            cardRepository = ::catalogWithoutEverflameEquip,
        ) {
            castSpellByName(ISAMARU).shouldBeTrue()
            passUntilResolved()

            val offer = activationOffers(EVERFLAME).single()
            assertSoftly {
                offer.manaCostList.sumOf { it.count } shouldBe 3
                offer.abilityGrpId shouldBe 0
                offer.uniqueAbilityId shouldBe 0
            }
        }

        for ((plains, quotedCost) in listOf(4 to 3, 1 to 0)) {
            session(
                "Everflame without a catalog row offers only equip {$quotedCost} with $plains Plains and Kíli",
                puzzle = irencragPuzzle(plains = plains),
                cardRepository = ::catalogWithoutEverflameEquip,
            ) {
                castSpellByName(ISAMARU).shouldBeTrue()
                passUntilResolved()

                val equips = activationOffers(EVERFLAME)
                val quoted = equips.single { action -> action.manaCostList.sumOf { it.count } == quotedCost }
                submitAction(
                    quoted
                        .toBuilder()
                        .clearManaCost()
                        .clearAutoTapSolution()
                        .build(),
                )
                selectTargets(listOf(human.battlefield.iid(ISAMARU)))
                passUntilResolved()
                assertSoftly {
                    human.battlefield.card(EVERFLAME).equipping shouldBe human.battlefield.card(ISAMARU)
                    human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped } shouldBe 1 + quotedCost
                    equips.size shouldBe 1
                }
            }
        }

        session(
            "Domesticated Watercourse gains separate equip {2} and equip {0} offers when it animates",
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Domesticated Watercourse;Kíli the Resourceful;Isamaru, Hound of Konda;Mox Amber;Island;Swamp;Plains;Plains
                humanlibrary=Plains;Plains;Plains
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            activateAbility("Domesticated Watercourse").shouldBeTrue()
            passUntilResolved()
            assertEquipCosts("Domesticated Watercourse", 2)
        }

        session(
            "Captain Rex Nebula gives Heart of Kiran a crew ability with both payment options",
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Captain Rex Nebula;Heart of Kiran;Garruk Wildspeaker|Counters:LOYALTY=3;Grizzly Bears;Hill Giant
                humanlibrary=Forest;Forest;Forest
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val heart = "Heart of Kiran"
            passPriority()
            selectTargets(listOf(human.battlefield.iid(heart)))
            passUntilResolved()

            val catalog = bridge.cardRepository
            val rexId = requireNotNull(catalog.findGrpIdByName("Captain Rex Nebula"))
            val crewTwoId = requireNotNull(catalog.findGrantedKeywordAbilityGrpId(rexId, "Crew:2"))
            val crew = activationOffers(heart).filter { it.abilityGrpId == crewTwoId }
            assertSoftly {
                crew.size shouldBe 2
                crew.map { it.uniqueAbilityId }.distinct().size shouldBe 2
                crew.none { it.uniqueAbilityId == 0 } shouldBe true
            }
        }
    })

private fun Action.price(): Int = manaCostList.sumOf { it.count }

private fun Action.compactReply(): Action = toBuilder().clearManaCost().clearAutoTapSolution().build()

private fun MatchFlowHarness.activationOffers(
    card: String,
    inactive: Boolean = false,
): List<Action> {
    val iid = human.battlefield.iid(card)
    val request = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq
    val actions = if (inactive) request.inactiveActionsList else request.actionsList
    return actions.filter { it.instanceId == iid && it.actionType == ActionType.Activate_add3 }
}

private fun MatchFlowHarness.assertEquipCosts(
    card: String,
    printedCost: Int,
) {
    val equips = activationOffers(card).filter { it.abilityGrpId != 0 && it.uniqueAbilityId != 0 }
    assertSoftly {
        equips.map { action -> action.manaCostList.sumOf { it.count } }.sorted() shouldBe listOf(0, printedCost)
        equips.map { it.abilityGrpId }.distinct().size shouldBe 1
        equips.map { it.uniqueAbilityId }.distinct().size shouldBe 2
    }
}

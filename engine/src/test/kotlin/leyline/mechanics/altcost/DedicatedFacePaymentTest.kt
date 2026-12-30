package leyline.mechanics.altcost

import forge.card.CardStateName
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.exile
import leyline.testkit.hand
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class DedicatedFacePaymentTest :
    SessionTest({
        val jodah = "Jodah, Archmage Eternal"
        val omni = "Omniscience"
        val jidoor = "Jidoor, Aristocratic Capital"
        val regent = "Scavenger Regent"
        val islands = List(6) { "Island" }.joinToString(";")
        val basics = "Plains;Island;Swamp;Mountain;Forest"

        session(
            "Overture can pay its printed price instead of Jodah's price",
            puzzle = board(jidoor, islands, jodah),
            fullControl = true,
        ) {
            val offer = faceOffer(jidoor, ActionType.CastAdventure)
            offer.manaCostList.sumOf { it.count } shouldBe 6
            submitAction(faceReply(offer))
            selectTargets(listOf(OPPONENT_SEAT))
            passUntilResolved()
            assertSoftly {
                human.exile.card(jidoor).isOnAdventure shouldBe true
                tappedLands() shouldBe 6
            }
        }

        session(
            "Exude Toxin can pay Jodah's price when its printed cost needs another Swamp",
            puzzle = board(regent, basics, jodah),
            fullControl = true,
        ) {
            val offer = faceOffer(regent, ActionType.CastOmen)
            offer.manaCostList.flatMap { it.colorList }.toSet() shouldBe
                setOf(ManaColor.White_afc9, ManaColor.Blue_afc9, ManaColor.Black_afc9, ManaColor.Red_afc9, ManaColor.Green_afc9)
            submitAction(faceReply(offer))
            passUntilResolved()
            assertSoftly {
                human.getCardsIn(ZoneType.Library).count { it.name == regent } shouldBe 1
                tappedLands() shouldBe 5
            }
        }

        val curator = "Stormkeld Curator"
        session(
            "Giant Secrets with three Islands keeps a positive X under Omniscience",
            puzzle = board(curator, "Island;Island;Island", omni),
            fullControl = true,
        ) {
            val offer = faceOffer(curator, ActionType.CastAdventure)
            offer.manaCostList.flatMap { it.colorList } shouldContain ManaColor.X
            nextNumericInput(1)
            submitAction(faceReply(offer))
            passUntilResolved()
            assertSoftly {
                human.exile.card(curator).isOnAdventure shouldBe true
                human.getCardsIn(ZoneType.Hand).size shouldBe 1
                tappedLands() shouldBe 3
            }
        }

        for ((grant, permanent) in listOf(omni to omni, "As Foretold" to "As Foretold|Counters:TIME=4")) {
            session(
                "Exude Toxin with three Swamps keeps a positive X under $grant",
                puzzle = board(regent, "Swamp;Swamp;Swamp", permanent),
                fullControl = true,
            ) {
                val offer = faceOffer(regent, ActionType.CastOmen)
                offer.manaCostList.flatMap { it.colorList } shouldContain ManaColor.X
                nextNumericInput(1)
                submitAction(faceReply(offer))
                passUntilResolved()
                assertSoftly {
                    human.getCardsIn(ZoneType.Library).count { it.name == regent } shouldBe 1
                    ai.getCardsIn(ZoneType.Graveyard).any { it.name == "Llanowar Elves" } shouldBe true
                    tappedLands() shouldBe 3
                }
            }
        }

        val party = "An Unexpected Party"
        session(
            "At the Door stays free if the only affordable positive X makes its mana value illegal",
            puzzle = board(party, "Plains;Plains;Plains;Plains", omni, opponentPermanent = "Void Winnower"),
            fullControl = true,
        ) {
            val offer = faceOffer(party, ActionType.CastAdventure)
            offer.manaCostCount shouldBe 0
            submitAction(faceReply(offer))
            passUntilResolved()
            assertSoftly {
                human.exile.card(party).isOnAdventure shouldBe true
                human.getCardsIn(ZoneType.Battlefield).count { it.isToken } shouldBe 0
                tappedLands() shouldBe 0
            }
        }

        for (lands in listOf("", "Swamp;Mountain;$islands")) {
            session(
                "Tibalt is cast for free under Omniscience ${if (lands.isEmpty()) "without lands" else "with mana for either cost"}",
                puzzle = board("Valki, God of Lies", lands, omni),
                fullControl = true,
            ) {
                val offer = faceOffer("Valki, God of Lies", ActionType.CastMdfc)
                offer.manaCostCount shouldBe 0
                submitAction(offer.toBuilder().clearManaCost().build())
                passUntilResolved()
                assertSoftly {
                    human.getCardsIn(ZoneType.Battlefield).single { it.isModal }.name shouldBe "Tibalt, Cosmic Impostor"
                    tappedLands() shouldBe 0
                }
            }
        }

        session(
            "Tibalt can use Jodah's payable mana price",
            puzzle = board("Valki, God of Lies", basics, jodah),
            fullControl = true,
        ) {
            val offer = faceOffer("Valki, God of Lies", ActionType.CastMdfc)
            offer.manaCostList.sumOf { it.count } shouldBe 5
            submitAction(offer.toBuilder().clearManaCost().build())
            passUntilResolved()
            assertSoftly {
                human.getCardsIn(ZoneType.Battlefield).single { it.isModal }.name shouldBe "Tibalt, Cosmic Impostor"
                tappedLands() shouldBe 5
            }
        }

        val room = "Mirror Room // Fractured Realm"
        session(
            "Fractured Realm can pay its printed price instead of Jodah's price",
            puzzle = board(room, "$islands;Island", jodah),
            fullControl = true,
        ) {
            val offer = faceOffer(room, ActionType.CastRightRoom)
            offer.manaCostList.sumOf { it.count } shouldBe 7
            submitAction(faceReply(offer))
            passUntilResolved()
            assertSoftly {
                human.getCardsIn(ZoneType.Battlefield).single { it.isRoom }.unlockedRooms shouldBe setOf(CardStateName.RightSplit)
                tappedLands() shouldBe 7
            }
        }

        session(
            "Fractured Realm does not switch to an unlabelled life cost",
            puzzle = board(room, "Island;Island;Island", "Cramped Vents|UnlockedRoom:RightSplit"),
            fullControl = true,
        ) {
            val iid = human.hand.iid(room)
            val window = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq

            fun rightDoor(action: Action) = action.instanceId == iid && action.actionType == ActionType.CastRightRoom
            val inactive = window.inactiveActionsList.singleOrNull(::rightDoor)
            assertSoftly {
                window.actionsList.count(::rightDoor) shouldBe 0
                inactive?.manaCostList?.sumOf { it.count } shouldBe 7
                human.life shouldBe 20
            }
        }
    })

private fun board(
    card: String,
    lands: String,
    grant: String,
    opponentPermanent: String = "Llanowar Elves",
) = """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=$card
    humanbattlefield=$grant${if (lands.isEmpty()) "" else ";$lands"}
    aibattlefield=$opponentPermanent
    humanlibrary=Island;Island
    ailibrary=Forest;Forest;Forest;Forest
    """.trimIndent()

private fun MatchFlowHarness.faceOffer(
    card: String,
    kind: ActionType,
): Action {
    val iid = human.hand.iid(card)
    val window = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq
    val offers = window.actionsList.filter { it.actionType == kind && it.instanceId == iid }
    offers.map { it.alternativeGrpId } shouldBe listOf(0)
    return offers.single()
}

private fun faceReply(offer: Action): Action =
    Action
        .newBuilder()
        .setActionType(offer.actionType)
        .setInstanceId(offer.instanceId)
        .build()

private fun MatchFlowHarness.tappedLands() = human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped }

package leyline.mechanics.fuse

import forge.game.keyword.Keyword
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.bridge.getAllCastableAbilities
import leyline.game.data.CardRepository
import leyline.game.data.ForgeCardRepository
import leyline.game.mapping.ZoneIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.allGameObjects
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

/** Casting a split card with Fuse through the offer the player picks: both halves, or one (CR 702.102). */
class FuseCastTest :
    SessionTest({
        fun board(grant: String? = null) =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Alive // Well${if (grant == null) "" else ";Shock"}
            humanbattlefield=Forest;Forest;Forest;Forest;Plains${if (grant == null) "" else ";$grant;Grizzly Bears;Mountain"}
            humanlibrary=Forest;Forest
            ailibrary=Forest;Forest
            """.trimIndent()

        fun MatchFlowHarness.casts(name: String): List<Action> {
            val iid = human.hand.iid(name)
            return allMessages
                .last { it.hasActionsAvailableReq() }
                .actionsAvailableReq.actionsList
                .filter { it.actionType == ActionType.Cast && it.instanceId == iid }
        }

        fun MatchFlowHarness.castOffer(faceName: String): Action =
            casts("Alive // Well").single { bridge.cardRepository.findNameByGrpId(it.grpId) == faceName }

        fun MatchFlowHarness.centaurs() = human.getCardsIn(ZoneType.Battlefield).count { it.isToken && it.isCreature }

        session(
            "without a grant row each split spell keeps its single unmarked free cast",
            puzzle = board("Omniscience"),
            cardRepository = {
                object : CardRepository by ForgeCardRepository.open() {
                    override fun findAbilityLocalization(abilityGrpId: Int) = null
                }
            },
        ) {
            val offers = casts("Alive // Well")
            offers.map { it.alternativeGrpId to it.manaCostCount } shouldBe List(3) { 0 to 0 }
            submitAction(castOffer("Alive // Well"))
            passUntilResolved()
            centaurs() shouldBe 1
            human.life shouldBe 24
        }

        val zaffai = "Zaffai and the Tempests"
        for (grant in listOf(zaffai, "Omniscience")) {
            for ((face, mana) in mapOf("Alive" to 4, "Well" to 1, "Alive // Well" to 5)) {
                for (free in listOf(false, true)) {
                    val cost = if (free) 0 else mana
                    session("$face under $grant for $cost mana", puzzle = board(grant), fullControl = true) {
                        val cards = bridge.cardRepository
                        val row =
                            cards
                                .findByGrpId(cards.findGrpIdByName(grant)!!)!!
                                .abilityIds
                                .single()
                                .first
                        val offers = casts("Alive // Well").filter { cards.findNameByGrpId(it.grpId) == face }
                        offers.map { it.alternativeGrpId } shouldContainExactlyInAnyOrder listOf(0, row)
                        val offer = offers.single { it.alternativeGrpId == if (free) row else 0 }
                        offer.abilityGrpId shouldBe 0
                        offer.manaCostList.sumOf { it.count } shouldBe cost
                        val creatures = human.getCardsIn(ZoneType.Battlefield).count { it.isCreature }
                        submitAction(
                            offer
                                .toBuilder()
                                .clearManaCost()
                                .clearShouldStop()
                                .clearFacetId()
                                .build(),
                        )
                        passUntilResolved()
                        val tokens = if (face == "Well") 0 else 1
                        assertSoftly {
                            centaurs() shouldBe tokens
                            human.life shouldBe if (face == "Alive") 20 else 20 + 2 * (creatures + tokens)
                            human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped } shouldBe cost
                            casts("Shock").any { it.alternativeGrpId == row } shouldBe (grant != zaffai || !free)
                        }
                    }
                }
            }
        }

        session("the fused cast resolves both halves in order", puzzle = board()) {
            val cast = messageSnapshot()
            submitAction(castOffer("Alive // Well"))
            val stackSpell =
                messagesSince(cast).allGameObjects().first {
                    it.type == GameObjectType.Card && it.zoneId == ZoneIds.STACK
                }
            passUntilResolved()
            // Alive makes the Centaur first, so Well counts it.
            assertSoftly {
                bridge.cardRepository.findNameByGrpId(stackSpell.grpId) shouldBe "Alive // Well"
                centaurs() shouldBe 1
                human.life shouldBe 22
                human.getCardsIn(ZoneType.Graveyard).map { it.name } shouldBe listOf("Alive // Well")
                human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped } shouldBe 5
            }
        }

        session("casting one half resolves only that half", puzzle = board()) {
            submitAction(castOffer("Alive"))
            passUntilResolved()
            assertSoftly {
                centaurs() shouldBe 1
                human.life shouldBe 20
                human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped } shouldBe 4
            }
        }

        for ((face, cost) in mapOf("Alive" to 4, "Well" to 1)) {
            session(
                "Kess can cast $face from the graveyard for $cost mana",
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humangraveyard=Alive // Well;Shock
                    humanbattlefield=Kess, Dissident Mage;Forest;Forest;Forest;Forest;Plains;Mountain
                    humanlibrary=Forest;Forest
                    ailibrary=Forest;Forest
                    """.trimIndent(),
                fullControl = true,
            ) {
                val splitId = human.graveyard.iid("Alive // Well")
                val shockId = human.graveyard.iid("Shock")

                fun currentCasts() =
                    allMessages
                        .last { it.hasActionsAvailableReq() }
                        .actionsAvailableReq.actionsList
                        .filter { it.actionType == ActionType.Cast }

                currentCasts().any { it.instanceId == shockId } shouldBe true
                val card = human.graveyard.card("Alive // Well")
                val legal = getAllCastableAbilities(card, human)
                legal.map { it.payCosts.totalMana.cmc } shouldContainExactlyInAnyOrder listOf(1, 4)
                val choices = currentCasts().filter { it.instanceId == splitId }
                val catalog = bridge.cardRepository
                choices.map { catalog.findNameByGrpId(it.grpId) } shouldContainExactlyInAnyOrder listOf("Alive", "Well")
                val offer = choices.single { catalog.findNameByGrpId(it.grpId) == face }
                offer.manaCostList.sumOf { it.count } shouldBe cost
                val start = messageSnapshot()
                submitAction(offer)
                val stackSpell =
                    messagesSince(start).allGameObjects().first {
                        it.type == GameObjectType.Card && it.zoneId == ZoneIds.STACK
                    }
                passUntilResolved()
                assertSoftly {
                    catalog.findNameByGrpId(stackSpell.grpId) shouldBe face
                    human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped } shouldBe cost
                    centaurs() shouldBe if (face == "Alive") 1 else 0
                    human.life shouldBe if (face == "Well") 22 else 20
                    human.getCardsIn(ZoneType.Exile).map { it.name } shouldBe listOf("Alive // Well")
                    currentCasts().any { it.instanceId == shockId } shouldBe false
                }
            }
        }

        session(
            "a permission from Light Up the Stage allows a half but not Fuse",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Light Up the Stage
                humanbattlefield=Mountain;Mountain;Mountain;Forest;Forest;Forest;Forest;Plains
                humanlibrary=Alive // Well;Forest;Forest
                ailibrary=Forest;Forest
                """.trimIndent(),
        ) {
            castSpellByName("Light Up the Stage") shouldBe true
            passUntilResolved()
            val card = human.exile.card("Alive // Well")
            val legal = getAllCastableAbilities(card, human)
            legal.map { it.payCosts.totalMana.cmc } shouldContainExactlyInAnyOrder listOf(1, 4)
            legal.any { it.isKeyword(Keyword.FUSE) } shouldBe false
            val iid = human.exile.iid("Alive // Well")
            val offer =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .first { it.instanceId == iid && it.actionType == ActionType.Cast }
            val cost = offer.manaCostList.sumOf { it.count }
            (cost == 1 || cost == 4) shouldBe true
            submitAction(offer)
            passUntilResolved()
            assertSoftly {
                centaurs() shouldBe if (cost == 4) 1 else 0
                human.life shouldBe 20
                human.graveyard.card("Alive // Well").name shouldBe "Alive // Well"
                human.getCardsIn(ZoneType.Battlefield).count { it.isLand && it.isTapped } shouldBe 3 + cost
            }
        }
    })

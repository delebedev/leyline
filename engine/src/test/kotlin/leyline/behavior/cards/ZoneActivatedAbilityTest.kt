package leyline.behavior.cards

import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.ints.shouldNotBeZero
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.game.data.KeywordAbilityIds
import leyline.testkit.SessionTest
import leyline.testkit.beOnBattlefieldOf
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class ZoneActivatedAbilityTest :
    SessionTest({
        session(
            "a suspended Greater Gargadon offers its exile ability and the ability removes a time counter",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Greater Gargadon
                humanbattlefield=Mountain;Grizzly Bears
                humanlibrary=Forest;Forest;Forest
                ailibrary=Forest;Forest;Forest
            """,
        ) {
            val grpId = bridge.cardRepository.findGrpIdByName("Greater Gargadon")!!
            val suspend = bridge.cardRepository.findKeywordAbilityGrpId(grpId, KeywordAbilityIds.SUSPEND)!!
            val suspended = castSpellByName("Greater Gargadon", alternativeGrpId = suspend)
            val gargadon = human.getZone(ZoneType.Exile).cards.single { it.name == "Greater Gargadon" }
            val iid = bridge.instanceId(gargadon)
            val offer =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.actionType == ActionType.Activate_add3 && it.instanceId == iid }
            assertSoftly {
                suspended shouldBe true
                gargadon.getCounters(CounterEnumType.TIME) shouldBe 10
                offer.abilityGrpId.shouldNotBeZero()
            }

            submitAction(offer)
            respondToEffectCost(listOf(human.battlefield.iid("Grizzly Bears")))
            val resolved = passUntil(maxPasses = 5) { game().stack.isEmpty }
            assertSoftly {
                resolved shouldBe true
                gargadon.getCounters(CounterEnumType.TIME) shouldBe 9
                human.isCardInPlay("Grizzly Bears") shouldBe false
                gargadon.zone.zoneType shouldBe ZoneType.Exile
            }
        }

        session(
            "Torrent Elemental's exile ability is offered with an auto-tap solution and returns it",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanexile=Torrent Elemental
                humanbattlefield=Forest;Forest;Forest;Forest;Forest
                humanlibrary=Forest;Forest;Forest
                ailibrary=Forest;Forest;Forest
            """,
        ) {
            val elemental = human.getZone(ZoneType.Exile).cards.single { it.name == "Torrent Elemental" }
            val offer =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.actionType == ActionType.Activate_add3 && it.instanceId == bridge.instanceId(elemental) }
            assertSoftly {
                offer.abilityGrpId.shouldNotBeZero()
                offer.manaCostList.map { it.colorList to it.count }.toSet() shouldBe
                    setOf(
                        listOf(ManaColor.Black_afc9, ManaColor.Green_afc9) to 2,
                        listOf(ManaColor.Generic) to 3,
                    )
                offer.hasAutoTapSolution() shouldBe true
                offer.autoTapSolution.autoTapActionsList.size shouldBe 5
                offer.autoTapSolution.autoTapActionsList.all { cardByIid(it.instanceId)?.name == "Forest" } shouldBe true
            }

            submitAction(offer)
            val resolved = passUntil(maxPasses = 5) { game().stack.isEmpty }
            assertSoftly {
                resolved shouldBe true
                "Torrent Elemental" should beOnBattlefieldOf(human)
                human.battlefield.card("Torrent Elemental").isTapped shouldBe true
            }
        }
    })

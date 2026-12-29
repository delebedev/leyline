package leyline.match

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.game.mapping.ZoneIds.BATTLEFIELD
import leyline.testkit.TestCardRegistry
import leyline.testkit.selectTargetsResp
import leyline.testkit.submitTargetsReq
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

class HumanMatchNamePromptTest :
    FunSpec({
        tags(IntegrationTag)

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
        }

        test("a hand looked at before naming a card reaches only the player who names it, also after a rejoin") {
            val namer = "[Commander]\n1 Etali, Primal Storm\n[Deck]\n50 Mountain\n49 Sorcerous Spyglass"
            HumanMatchFixture(
                landDeck("Ghalta, Primal Hunger", TABLE_LANDS[0]),
                namer,
                variant = "commander",
                dieRollWinner = 2,
                moreDecks =
                    listOf(
                        landDeck("Sheoldred, Whispering One", TABLE_LANDS[2]),
                        landDeck("Isamaru, Hound of Konda", TABLE_LANDS[3]),
                    ),
                people = setOf(1, 2, 3, 4),
            ).use { match ->
                match.keepAll()
                val spyglass = checkNotNull(TestCardRegistry.repo.findGrpIdByName("Sorcerous Spyglass"))
                val opponent = match.castSpell(2, spyglass) { it.hasSelectTargetsReq() }
                match.reply(2, opponent, selectTargetsResp(listOf(3)))
                val (_, chosen) = match.awaitGre(2) { it.hasSelectTargetsReq() }
                match.reply(2, chosen, submitTargetsReq())
                match.awaitGre(2) { it.hasStringInputReq() }
                val looks = {
                    val view = match.view(2)
                    view.zones.values
                        .filter { it.type == ZoneType.Revealed }
                        .flatMap { it.objectInstanceIdsList }
                        .map { view.objects.getValue(it) }
                        .map { it.ownerSeatId to it.grpId }
                        .distinct()
                }
                val swamps = listOf(3 to checkNotNull(TestCardRegistry.repo.findGrpIdByName("Swamp")))
                looks() shouldBe swamps
                match.detachGuest()
                match.connect(2)
                val (_, rejoined) = match.awaitGre(2) { it.hasStringInputReq() }
                looks() shouldBe swamps
                match.reply(2, rejoined, nameCard("Lightning Bolt"))
                match.awaitGre(2) { gre -> gre.gameStateMessage.gameObjectsList.any { it.grpId == spyglass && it.zoneId == BATTLEFIELD } }
                assertSoftly {
                    looks().shouldBeEmpty()
                    listOf(1, 3, 4).associateWith { match.revealedTo(it).size } shouldBe mapOf(1 to 0, 3 to 0, 4 to 0)
                }
            }
        }
    })

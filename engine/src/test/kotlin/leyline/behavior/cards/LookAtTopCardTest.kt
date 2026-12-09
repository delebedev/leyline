package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.Visibility

private fun board(
    state: String,
    name: String,
) = "[metadata]\nName:$name\nGoal:Survive\nTurns:5\nDifficulty:Easy\nDescription:$name\n\n[state]\n" +
    state.trimIndent()

/**
 * "Look at the top card of your library, then you may ..." effects send the looked-at card to its
 * owner, privately, before the optional choice that depends on it.
 */
class LookAtTopCardTest :
    SessionTest({

        fun MatchFlowHarness.looksAtTopThenAsks(
            walker: String,
            abilityIndex: Int,
            topCardName: String,
        ): Int {
            val top = human.getZone(ZoneType.Library).cards.first()
            top.name shouldBe topCardName
            val topIid = bridge.instanceId(top)
            activateAbility(walker, abilityIndex) shouldBe true
            passUntil(maxPasses = 6) { allMessages.any { it.hasOptionalActionMessage() } } shouldBe true
            val promptAt = allMessages.indexOfFirst { it.hasOptionalActionMessage() }
            val obj =
                allMessages
                    .take(promptAt)
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.gameObjectsList }
                    .lastOrNull { it.instanceId == topIid }
            // protocol: IdentityAndZones.own-library-look
            withClue("the looked-at card reaches the controller before the choice") {
                obj shouldNotBe null
                assertSoftly {
                    obj!!.grpId shouldBe bridge.cardRepository.findGrpIdByName(topCardName)
                    obj.zoneId shouldBe ZoneIds.P1_LIBRARY
                    obj.visibility shouldBe Visibility.Private
                    obj.viewersList shouldBe listOf(1)
                }
            }
            return topIid
        }

        session(
            "Sorin the Mirthless +1 shows the looked-at card and the reveal choice names it",
            forgeCatalog = true,
            puzzle =
                board(
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Sorin the Mirthless|Counters:LOYALTY=4;Swamp
                    humanlibrary=Lightning Bolt;Swamp;Swamp;Swamp
                    ailibrary=Forest;Forest;Forest;Forest;Forest;Forest
                    """,
                    "Sorin plus one",
                ),
        ) {
            val topIid = looksAtTopThenAsks("Sorin the Mirthless", 0, "Lightning Bolt")
            allMessages.first { it.hasOptionalActionMessage() }.optionalActionMessage.sourceId shouldBe topIid
        }

        session(
            "Nissa, Steward of Elements 0 shows the looked-at card before the optional put",
            forgeCatalog = true,
            puzzle =
                board(
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Nissa, Steward of Elements|Counters:LOYALTY=3;Forest
                    humanlibrary=Forest;Swamp;Swamp;Swamp
                    ailibrary=Forest;Forest;Forest;Forest;Forest;Forest
                    """,
                    "Nissa zero",
                ),
        ) {
            looksAtTopThenAsks("Nissa, Steward of Elements", 1, "Forest") shouldNotBe 0
        }
    })

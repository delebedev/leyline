package leyline.mechanics.mdfc

import forge.card.CardStateName
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.buildMdfcBackLandAbility
import leyline.bridge.getAllCastableAbilities
import leyline.game.mapping.ActionMapper
import leyline.game.snapshot.SnapshotCapture
import leyline.testkit.BoardTest
import leyline.testkit.humanPlayer
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType

@Suppress("WeakAssertionOnly")
class MdfcActionTest :
    BoardTest({

        fun actionsFor(
            actions: List<Action>,
            iid: Int,
            actionType: ActionType,
        ): List<Action> = actions.filter { it.actionType == actionType && it.instanceId == iid }

        test("spell-front land-back MDFC offers exactly one land play and no back-face cast") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    repeat(5) { addCard("Island", human, ZoneType.Battlefield) }
                    addCard("Umara Wizard", human, ZoneType.Hand)
                }
            val human = game.humanPlayer
            val iid = human.hand.iid("Umara Wizard")

            val actions = ActionMapper.buildFromSnapshot(1, SnapshotCapture.run(game, b, "test", 0), b)

            val offers = actions.actionsList.filter { it.instanceId == iid }
            offers.map { it.actionType }.shouldContainExactlyInAnyOrder(ActionType.Cast, ActionType.PlayMdfc)
            actionsFor(actions.inactiveActionsList, iid, ActionType.CastMdfc).shouldBeEmpty()
            val landFace = offers.single { it.actionType == ActionType.PlayMdfc }
            // protocol: MDFC.play-fields, MDFC.request-face
            assertSoftly {
                landFace.grpId shouldBe b.cardRepository.findGrpIdByNameAnyFace("Umara Skyfalls")
                landFace.facetId shouldBe iid
                landFace.abilityGrpId shouldBe 0
                landFace.sourceId shouldBe 0
                landFace.manaCostCount shouldBe 0
            }
        }

        test("spell-back MDFC offers CastMdfc with spell-face cost") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Plains", human, ZoneType.Battlefield)
                    addCard("Island", human, ZoneType.Battlefield)
                    addCard("Swamp", human, ZoneType.Battlefield)
                    addCard("Mountain", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Esika, God of the Tree", human, ZoneType.Hand)
                }
            val human = game.humanPlayer
            val iid = human.hand.iid("Esika, God of the Tree")

            val actions = ActionMapper.buildFromSnapshot(1, SnapshotCapture.run(game, b, "test", 0), b)

            val backSpell = actionsFor(actions.actionsList, iid, ActionType.CastMdfc).firstOrNull()
            // protocol: MDFC.cast-instance, MDFC.no-alternative
            assertSoftly {
                backSpell shouldNotBe null
                backSpell!!.grpId shouldBe 0
                backSpell.facetId shouldBe 0
                backSpell.alternativeGrpId shouldBe 0
                backSpell.manaCostCount shouldNotBe 0
            }
        }

        test("MDFC back land in the graveyard is not offered without permission") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    repeat(3) { addCard("Island", human, ZoneType.Battlefield) }
                    addCard("Silundi Vision", human, ZoneType.Graveyard)
                }
            val iid = game.humanPlayer.graveyard.iid("Silundi Vision")

            val actions = ActionMapper.buildFromSnapshot(1, SnapshotCapture.run(game, b, "test", 0), b)

            actionsFor(actions.actionsList, iid, ActionType.PlayMdfc).shouldBeEmpty()
            actionsFor(actions.inactiveActionsList, iid, ActionType.PlayMdfc).shouldBeEmpty()
        }

        test("MDFC accept helpers resolve backside spell and land abilities") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Plains", human, ZoneType.Battlefield)
                    addCard("Island", human, ZoneType.Battlefield)
                    addCard("Swamp", human, ZoneType.Battlefield)
                    addCard("Mountain", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Esika, God of the Tree", human, ZoneType.Hand)
                    addCard("Silundi Vision", human, ZoneType.Hand)
                }
            val human = game.humanPlayer
            val esika = human.hand.card("Esika, God of the Tree")
            val silundi = human.hand.card("Silundi Vision")

            val castable = getAllCastableAbilities(esika, human)
            val backSpell = castable.firstOrNull { it.cardStateName == CardStateName.Backside && it.isSpell && !it.isLandAbility }
            val landAbility = buildMdfcBackLandAbility(silundi)
            landAbility?.activatingPlayer = human

            assertSoftly {
                backSpell shouldNotBe null
                castable.indexOfFirst { it === backSpell } shouldNotBe -1
                landAbility shouldNotBe null
                landAbility!!.cardStateName shouldBe CardStateName.Backside
                landAbility.canPlay() shouldBe true
            }

            // Keep bridge allocated for both hand cards; catches accidental iid assumptions in setup.
            b.instanceId(esika) shouldNotBe b.instanceId(silundi)
        }
    })

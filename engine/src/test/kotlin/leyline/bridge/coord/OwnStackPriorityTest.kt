package leyline.bridge.coord

import forge.game.ability.ApiType
import forge.game.phase.PhaseType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.testkit.SessionTest
import leyline.testkit.isTriggerOrder
import leyline.testkit.settingsMessage
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.SmartStopsSetting

class OwnStackPriorityTest :
    SessionTest({
        fun puzzle(
            board: String,
            hand: String,
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$hand;Forest
            humanbattlefield=$board
            humanlibrary=Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest
            ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
            """.trimIndent()

        fun MatchFlowHarness.orderedTriggers() {
            if (allMessages.last().isTriggerOrder()) respondToTriggerOrderAutomatically()
        }

        val station = "Blasting Station"
        session(
            "a tapped Station can fire between two untaps",
            puzzle = puzzle("Plains;Plains;$station|Tapped", "Raise the Alarm"),
        ) {
            castSpellByName("Raise the Alarm") shouldBe true
            orderedTriggers()
            passUntil { game().stack.size() == 1 && hasPendingAction() } shouldBe true
            assertSoftly {
                game().stack.peekAbility().api shouldBe ApiType.Untap
                human.battlefield.card(station).isTapped shouldBe false
                activateAbility(station) shouldBe true
            }
            selectTargets(listOf(2))
            respondToEffectCost(listOf(human.battlefield.iid("Soldier Token")))
            passUntilResolved()
            assertSoftly {
                ai.life shouldBe 19
                human.battlefield.card(station).isTapped shouldBe false
            }
        }

        session(
            "an untap of chosen lands does not offer the creature's granted tap ability",
            puzzle = puzzle("Shriekwood Devourer;Cryptolith Rite;Grizzly Bears", "Forest"),
        ) {
            passUntil { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
            declareAttackers(listOf(human.battlefield.iid("Grizzly Bears")))
            game().stack.isEmpty shouldBe true
            ai.life shouldBe 18
        }

        session(
            "Thornbite Staff grants an untap with an implicit source",
            puzzle =
                puzzle(
                    "Centaur Courser|Id:1;Thornbite Staff|AttachedTo:1;Memnite;Memnite;Mountain;Mountain;Mountain;Mountain",
                    "Pyroclasm",
                ),
        ) {
            castSpellByName("Pyroclasm") shouldBe true
            orderedTriggers()
            game().stack.peekAbility().api shouldBe ApiType.Untap
            activateAbility("Centaur Courser") shouldBe true
            selectTargets(listOf(2))
            passUntilResolved()
            assertSoftly {
                ai.life shouldBe 19
                human.battlefield.card("Centaur Courser").isTapped shouldBe false
            }
        }

        session(
            "a different trigger above the Station does not delay or repeat its offer",
            puzzle = puzzle("Forest;Forest;$station;Soul Warden", "Grizzly Bears"),
        ) {
            val start = messageSnapshot()
            castSpellByName("Grizzly Bears") shouldBe true
            val objects = messagesSince(start).flatMap { it.gameStateMessage.gameObjectsList }
            val stationId = human.battlefield.iid(station)
            val first = lastSelectNReq().idsList.single { id -> objects.last { it.instanceId == id }.parentId == stationId }
            respondToSelectN(listOf(first))
            game().stack.map { it.sourceCard.name } shouldBe listOf("Soul Warden", station)
            passPriority()
            assertSoftly {
                human.life shouldBe 21
                (game().stack.isEmpty || !hasPendingAction()) shouldBe true
            }
        }

        session(
            "the Station cannot fire while tapped even with another untapped ability",
            puzzle = puzzle("Forest;Forest;$station|Tapped;Worn Powerstone", "Grizzly Bears"),
        ) {
            assertSoftly {
                castSpellByName("Grizzly Bears") shouldBe true
                game().stack.isEmpty shouldBe true
                human.battlefield.card(station).isTapped shouldBe false
            }
        }

        session(
            "the untapped Station cannot pay a forbidden sacrifice",
            puzzle = puzzle("Forest;Forest;$station;Angel of Jubilation", "Grizzly Bears"),
        ) {
            assertSoftly {
                castSpellByName("Grizzly Bears") shouldBe true
                game().stack.isEmpty shouldBe true
                human.battlefield.card(station).isTapped shouldBe false
            }
        }

        session(
            "blink Mulldrifter in response to its evoke trigger",
            puzzle = puzzle("Island;Island;Island;Plains", "Mulldrifter;Cloudshift"),
            turns = 3,
        ) {
            val evoke =
                accumulator.actions!!.actionsList.single {
                    it.actionType == ActionType.Cast && it.instanceId == human.hand.iid("Mulldrifter") && it.alternativeGrpId != 0
                }
            castSpellByName("Mulldrifter", alternativeGrpId = evoke.alternativeGrpId) shouldBe true
            orderedTriggers()
            game().stack.peekAbility().api shouldBe ApiType.Sacrifice
            val before = human.battlefield.iid("Mulldrifter")
            castSpellByName("Cloudshift") shouldBe true
            selectTargets(listOf(before))
            passUntilResolved()
            human.battlefield.iid("Mulldrifter") shouldNotBe before
        }

        val uro = "Uro, Titan of Nature's Wrath"
        for (response in listOf("Unsummon", "Giant Growth")) {
            session(
                "Titan sacrifice with $response",
                puzzle =
                    puzzle("Forest;Forest;Forest;Island;Island;Island", "$uro;$response")
                        .replace("$response;Forest", response)
                        .replace("humanlibrary=Forest", "humanlibrary=Colossal Dreadmaw"),
                turns = 3,
            ) {
                castSpellByName(uro) shouldBe true
                orderedTriggers()
                if (response == "Unsummon") {
                    game().stack.peekAbility().api shouldBe ApiType.Sacrifice
                    castSpellByName(response) shouldBe true
                    selectTargets(listOf(human.battlefield.iid(uro)))
                    passUntilResolved()
                    human.hand.card(uro).name shouldBe uro
                } else {
                    game().stack.isEmpty shouldBe true
                    human.graveyard.card(uro).name shouldBe uro
                }
            }
        }

        session(
            "Urza's Saga can tap before its last chapter but skips the second",
            puzzle = puzzle("Plains", "Urza's Saga"),
            turns = 6,
        ) {
            assertSoftly {
                playLand("Urza's Saga") shouldBe true
                passUntil { !game().stack.isEmpty } shouldBe true
                game().stack.peekAbility().isLastChapter shouldBe true
                activateMana("Urza's Saga") shouldBe true
                human.battlefield.card("Urza's Saga").isTapped shouldBe true
            }
        }

        for (land in listOf("Island", "Island|Tapped")) {
            session(
                "end step land untap with $land",
                puzzle = puzzle("Wilderness Reclamation;$land;Sol Ring", "Plains"),
                turns = 3,
            ) {
                val initial = turn()
                passUntil { turn() != initial || !game().stack.isEmpty } shouldBe true
                if (land == "Island") {
                    assertSoftly {
                        game().phaseHandler.phase shouldBe PhaseType.END_OF_TURN
                        game().stack.peekAbility().api shouldBe ApiType.UntapAll
                        activateMana("Island") shouldBe true
                    }
                    human.battlefield.card("Island").isTapped shouldBe true
                } else {
                    game().stack.isEmpty shouldBe true
                    human.battlefield.card("Island").isTapped shouldBe false
                }
            }
        }

        session(
            "Teferi's delayed untap allows floating mana before land selection",
            puzzle = puzzle("Teferi, Hero of Dominaria|Counters:LOYALTY=4;Island", "Plains"),
            turns = 3,
        ) {
            assertSoftly {
                activateAbility("Teferi, Hero of Dominaria") shouldBe true
                passUntil { game().phaseHandler.phase == PhaseType.END_OF_TURN } shouldBe true
                game().stack.peekAbility().api shouldBe ApiType.Untap
                activateMana("Island") shouldBe true
            }
        }

        val lutri = "Lutri, the Spellchaser"
        session(
            "Lutri does not interrupt a creature spell",
            puzzle = puzzle("Forest;Forest;Island;Island;Island", "Grizzly Bears;$lutri"),
        ) {
            assertSoftly {
                castSpellByName("Grizzly Bears") shouldBe true
                game().stack.isEmpty shouldBe true
                human.battlefield.card("Grizzly Bears").isInPlay shouldBe true
            }
        }

        session(
            "disabling smart stops lets the original resolve despite affordable Lutri",
            puzzle = puzzle(List(6) { "Island" }.joinToString(";"), "Divination;$lutri"),
        ) {
            updateSettings(settingsMessage { smartStopsSetting = SmartStopsSetting.Disable_a188 })
            castSpellByName("Divination") shouldBe true
            assertSoftly {
                game().stack.isEmpty shouldBe true
                human.graveyard.card("Divination").name shouldBe "Divination"
                human.hand.card(lutri).name shouldBe lutri
            }
        }

        session(
            "Torpor Orb suppresses the entry trigger that would copy Divination",
            puzzle = puzzle("Torpor Orb;" + List(6) { "Island" }.joinToString(";"), "Divination;$lutri"),
        ) {
            castSpellByName("Divination") shouldBe true
            assertSoftly {
                game().stack.isEmpty shouldBe true
                human.graveyard.card("Divination").name shouldBe "Divination"
            }
        }

        session(
            "Twincast cannot copy See Double even though it can target it",
            puzzle = puzzle("Grizzly Bears;" + List(6) { "Island" }.joinToString(";"), "See Double;Twincast"),
        ) {
            val modal = castSpellUntilCastingTimeOptionsReq("See Double").getCastingTimeOptionReq(0).modalReq
            respondModalChoice(listOf(modal.modalOptionsList.last().grpId))
            selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
            game().stack.isEmpty shouldBe true
            human.graveyard.card("See Double").name shouldBe "See Double"
        }

        for ((response, lands) in listOf(
            lutri to 6,
            lutri to 5,
            "Twincast" to 5,
            "Dualcaster Mage" to 6,
            "Naru Meha, Master Wizard" to 7,
        )) {
            session(
                "copy Divination with $response and $lands lands",
                puzzle =
                    puzzle(
                        List(lands) { if (response == "Dualcaster Mage" && it >= 3) "Mountain" else "Island" }.joinToString(";"),
                        "Divination;$response",
                    ),
            ) {
                castSpellByName("Divination") shouldBe true
                if (response == lutri && lands == 5) {
                    game().stack.isEmpty shouldBe true
                    human.graveyard.card("Divination").name shouldBe "Divination"
                } else {
                    val target = game().stackZone.cards.single()
                    target.name shouldBe "Divination"
                    val stackId = bridge.instanceId(target)
                    castSpellByName(response) shouldBe true
                    selectTargets(listOf(stackId))
                    passUntilResolved()
                    human.getCardsIn(ZoneType.Hand).size shouldBe 5
                }
            }
        }
    })

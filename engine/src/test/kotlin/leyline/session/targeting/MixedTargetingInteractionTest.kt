package leyline.session.targeting

import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.beInGraveyardOf
import wotc.mtgo.gre.external.messaging.Messages.SelectTargetsReq

private fun SelectTargetsReq.candidateIds() =
    targetsList
        .single()
        .targetsList
        .map { it.targetInstanceId }
        .toSet()

class MixedTargetingInteractionTest :
    SessionTest({
        session(
            "Redcap can damage its controller's creature through an opponent's Emissary",
            puzzleFile = "data/puzzles/redcap-protection-targets.pzl",
            fullControl = true,
        ) {
            val bears = human.battlefield.iid("Grizzly Bears")
            val request =
                after {
                    castSpellByName("Murderous Redcap").shouldBeTrue()
                    passUntilResolved()
                }.expectOneSelectTargetsReq()
            val redcap = human.battlefield.iid("Murderous Redcap")
            request.candidateIds() shouldBe setOf(HUMAN_SEAT, bears, redcap)

            selectTargets(listOf(bears))
            passUntil(8) { human.getZone(ZoneType.Graveyard).cards.any { it.name == "Grizzly Bears" } }.shouldBeTrue()
            assertSoftly {
                "Grizzly Bears" should beInGraveyardOf(human)
                human.life shouldBe 20
                ai.life shouldBe 20
                ai.battlefield.card("Walking Corpse").damage shouldBe 0
            }
        }

        session(
            "Redcap can target itself as the only legal creature and offers itself again after persist",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Murderous Redcap
                humanbattlefield=Mountain;Mountain;Swamp;Swamp
                humanlibrary=Mountain
                aibattlefield=Serra's Emissary|ChosenType:Creature
                ailibrary=Plains
            """,
            fullControl = true,
        ) {
            val enters =
                after {
                    castSpellByName("Murderous Redcap").shouldBeTrue()
                    passUntilResolved()
                }.expectOneSelectTargetsReq()
            val firstRedcap = human.battlefield.iid("Murderous Redcap")
            enters.candidateIds() shouldBe setOf(HUMAN_SEAT, firstRedcap)

            selectTargets(listOf(firstRedcap))
            val before = messageSnapshot()
            val persists =
                after {
                    passUntil(8) { messagesSince(before).any { it.hasSelectTargetsReq() } }.shouldBeTrue()
                }.expectOneSelectTargetsReq()
            val returnedRedcap = human.battlefield.iid("Murderous Redcap")
            assertSoftly {
                persists.candidateIds() shouldBe setOf(HUMAN_SEAT, returnedRedcap)
                human.battlefield.card("Murderous Redcap").getCounters(CounterEnumType.M1M1) shouldBe 1
            }

            selectTargets(listOf(HUMAN_SEAT))
            passUntil(8) { human.life != 20 }.shouldBeTrue()
            human.life shouldBe 19
        }

        val protectedOpponent =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=Lava Spike;Sign in Blood
            humanbattlefield=Mountain;Swamp;Swamp
            humanlibrary=Mountain;Mountain
            aibattlefield=Absolute Virtue
            ailibrary=Plains
            """.trimIndent()

        session(
            "a mixed player or planeswalker spell offers both legal choices",
            puzzle = protectedOpponent.replace("Mountain;Swamp;Swamp", "Mountain;Swamp;Swamp;Liliana of the Veil|Counters:LOYALTY=3"),
            fullControl = true,
        ) {
            val liliana = human.battlefield.iid("Liliana of the Veil")
            castSpellUntilSelectTargetsReq("Lava Spike").candidateIds() shouldBe setOf(HUMAN_SEAT, liliana)
            selectTargets(listOf(liliana))
            passUntilResolved()
            "Liliana of the Veil" should beInGraveyardOf(human)
        }

        for ((spell, lifeLost) in listOf("Lava Spike" to 3, "Sign in Blood" to 2)) {
            session("$spell still asks when exactly one player and no card is legal", puzzle = protectedOpponent, fullControl = true) {
                castSpellUntilSelectTargetsReq(spell).candidateIds() shouldBe setOf(HUMAN_SEAT)
                selectTargets(listOf(HUMAN_SEAT))
                passUntilResolved()
                human.life shouldBe 20 - lifeLost
            }
        }
    })

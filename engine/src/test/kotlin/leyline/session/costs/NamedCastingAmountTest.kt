package leyline.session.costs

import forge.card.MagicColor
import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.copilot.DefaultDecisions
import leyline.copilot.SimDecision
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.beInExileOf
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beInHandOf
import leyline.testkit.beInZoneOf
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.NumericInputType
import wotc.mtgo.gre.external.messaging.Messages.ParameterType

class NamedCastingAmountTest :
    SessionTest({
        val creatures =
            listOf(
                "Grizzly Bears",
                "Runeclaw Bear",
                "Forest Bear",
                "Alpine Grizzly",
                "Balduvian Bears",
                "Bear Cub",
                "Ashcoat Bear",
                "Golden Bear",
                "Striped Bears",
            )
        for (targetCount in listOf(9, 1, 0)) {
            session(
                "March of Swirling Mist takes a separate exile count and casts with $targetCount targets under Zimone",
                fullControl = true,
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=March of Swirling Mist
                    humanbattlefield=Zimone, Infinite Analyst|Counters:P1P1=9;T:c_a_treasure_sac;T:c_a_treasure_sac
                    humanlibrary=Island;Island;Island
                    aibattlefield=${creatures.joinToString(";")}
                    ailibrary=Mountain;Mountain;Mountain
                    """.trimIndent(),
            ) {
                val march = "March of Swirling Mist"
                val zimone = human.battlefield.card("Zimone, Infinite Analyst")
                val targets = creatures.take(targetCount)
                val targetCards = creatures.map { ai.battlefield.card(it) }
                if (targetCount == 9) {
                    activateMana("Treasure Token", selectedColor = ManaColor.Blue_afc9) shouldBe true
                    human.manaPool.getAmountOfColor(MagicColor.BLUE) shouldBe 1
                }

                val x = if (targetCount == 9) 9 else 6
                val start = startMarch(march, "blue", pitch = 0, x = x)
                val group =
                    messagesSince(start)
                        .single { it.hasSelectTargetsReq() }
                        .selectTargetsReq.targetsList
                        .single()
                assertSoftly {
                    group.minTargets shouldBe 0
                    group.maxTargets shouldBe x
                    group.targetsList.map { it.targetInstanceId } shouldContainExactlyInAnyOrder
                        (creatures.map { ai.battlefield.iid(it) } + human.battlefield.iid(zimone.name))
                }
                if (targets.isEmpty()) submitTargets() else selectTargets(targets.map { ai.battlefield.iid(it) })

                assertSoftly {
                    game().stack.map { it.spellAbility.hostCard.name } shouldContainExactlyInAnyOrder listOf(zimone.name, march)
                    "Treasure Token" should beInZoneOf(ZoneType.Battlefield, human, count = 1)
                    human.manaPool.getAmountOfColor(MagicColor.BLUE) shouldBe 0
                }
                passUntilResolved()
                assertSoftly {
                    march should beInGraveyardOf(human)
                    zimone.getCounters(CounterEnumType.P1P1) shouldBe 11
                    targetCards.filter { it.isPhasedOut }.map { it.name } shouldBe targets
                }
            }
        }

        session(
            "March can exile one blue card to pay two less for its separately announced X",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=March of Swirling Mist;Opt;Mountain
                humanbattlefield=Island;Island
                humanlibrary=Island;Island;Island
                aibattlefield=Grizzly Bears
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val march = "March of Swirling Mist"
            val bear = ai.battlefield.card("Grizzly Bears")
            startMarch(march, "blue", pitch = 1, x = 3)
            val start = messageSnapshot()
            selectTargets(listOf(ai.battlefield.iid(bear.name)))
            val opt = human.hand.iid("Opt")
            val pitch =
                messagesSince(start)
                    .last { it.hasSelectTargetsReq() }
                    .selectTargetsReq.targetsList
                    .single()
            pitch.targetsList.map { it.targetInstanceId } shouldContainExactly listOf(opt)
            selectTargets(listOf(opt))
            passUntilResolved()
            assertSoftly {
                "Opt" should beInExileOf(human)
                march should beInGraveyardOf(human)
                "Mountain" should beInHandOf(human)
                human.getCardsIn(ZoneType.Battlefield).count { it.name == "Island" && it.isTapped } shouldBe 2
                bear.isPhasedOut shouldBe true
            }
        }

        session(
            "March of Otherworldly Light names the white-card amount while Repeal only asks for X",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=March of Otherworldly Light;Repeal
                humanbattlefield=Plains;Island;Island
                humanlibrary=Island;Island;Island
                aibattlefield=Ornithopter;Memnite
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            startMarch("March of Otherworldly Light", "white", pitch = 0, x = 0)
            selectTargets(listOf(ai.battlefield.iid("Ornithopter")))
            passUntilResolved()
            "Ornithopter" should beInExileOf(ai)

            val start = messageSnapshot()
            nextNumericInput(0)
            castSpellByName("Repeal") shouldBe true
            val request = messagesSince(start).single { it.hasNumericInputReq() }
            assertSoftly {
                request.numericInputReq.numericInputType shouldBe NumericInputType.ChooseX_ad80
                request.prompt.parametersList.none { it.parameterName == "instruction" } shouldBe true
            }
            selectTargets(listOf(ai.battlefield.iid("Memnite")))
            passUntilResolved()
            "Memnite" should beInHandOf(ai)
        }
    })

private fun MatchFlowHarness.startMarch(
    card: String,
    color: String,
    pitch: Int,
    x: Int,
): Int {
    val start = messageSnapshot()
    holdNextNumericInput()
    castSpellByName(card) shouldBe true
    val first = messagesSince(start).single { it.hasNumericInputReq() }
    assertSoftly {
        first.numericInputReq.numericInputType shouldBe NumericInputType.ChooseAnyAmount
        first.numericInputReq.minValue shouldBe 0
        DefaultDecisions.numericInput(first) shouldBe SimDecision.NumericInput(0)
        val instruction = first.prompt.parametersList.singleOrNull { it.parameterName == "instruction" }
        instruction?.type shouldBe ParameterType.NonLocalizedString
        instruction?.stringValue shouldBe "Choose how many $color cards to exile for $card"
    }

    nextNumericInput(x)
    respondToNumericInput(pitch)
    val requests = messagesSince(start).filter { it.hasNumericInputReq() }
    requests.map { it.numericInputReq.numericInputType } shouldContainExactly
        listOf(NumericInputType.ChooseAnyAmount, NumericInputType.ChooseX_ad80)
    requests
        .last()
        .prompt.parametersList
        .none { it.parameterName == "instruction" } shouldBe true
    return start
}

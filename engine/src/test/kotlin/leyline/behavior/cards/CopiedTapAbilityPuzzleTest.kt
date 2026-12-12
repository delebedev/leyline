package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.bridge.handoff.PlayerAction
import leyline.game.data.catalogKeywords
import leyline.game.mapping.ActionMapper
import leyline.game.snapshot.GsmSnapshot
import leyline.testkit.SessionTest
import leyline.testkit.after

/**
 * A copy that renames itself keeps the copied card's abilities: Irma, Part-Time Mutant copying a crewed
 * Mole Module gains Crew 2, and crewing her pays its tap cost.
 */
class CopiedTapAbilityPuzzleTest :
    SessionTest({

        session(
            "crew copied onto a renamed copy pays its tap cost",
            fullControl = true,
            puzzleFile = "data/puzzles/renamed-copy-crew.pzl",
        ) {
            val module = human.battlefield.card("Mole Module")
            val wurm = human.battlefield.card("Craw Wurm")
            val bears = human.battlefield.card("Grizzly Bears")
            activateAbility("Mole Module").shouldBeTrue()
            respondToEffectCost(listOf(human.battlefield.iid(wurm)))
            passUntil(maxPasses = 4) { module.isCreature }.shouldBeTrue()

            val irma = human.battlefield.card("Irma, Part-Time Mutant")
            val copied =
                passUntil(maxPasses = 8) {
                    val prompt = pendingPrompt()
                    when {
                        prompt?.hasSelectTargetsReq() == true -> selectTargets(listOf(human.battlefield.iid(module)))
                        prompt?.hasOptionalActionMessage() == true -> respondToOptionalAction(accept = true)
                    }
                    irma.keywords.any { it.original.startsWith("Crew") }
                }
            copied.shouldBeTrue()
            passUntil(maxPasses = 4) { game().stack.isEmpty }.shouldBeTrue()

            val crewOffer =
                ActionMapper
                    .buildProjectionFromSnapshot(1, GsmSnapshot.capture(game(), bridge, "test", 0), bridge)
                    .offers
                    .single {
                        val command = it.command as? PlayerAction.ActivateAbility
                        command?.ability?.isCrew == true && command.ability.hostCard.id == irma.id
                    }
            val moduleCrewRow =
                bridge.cardRepository
                    .findByGrpId(bridge.cardRepository.findGrpIdByName("Mole Module")!!)!!
                    .abilityIds
                    .map { it.first }
                    .single { "crew" in bridge.cardRepository.catalogKeywords(it) }
            val payment = after { submitAction(crewOffer.action) }.expectOnePayCostsReq()
            payment.effectCostReq.costSelection.idsList shouldContain human.battlefield.iid(bears)
            respondToEffectCost(listOf(human.battlefield.iid(bears)))
            passUntil(maxPasses = 4) { irma.isCreature && bears.isTapped }.shouldBeTrue()
            assertSoftly {
                isGameOver() shouldBe false
                crewOffer.action.abilityGrpId shouldBe moduleCrewRow
                bears.isTapped.shouldBeTrue()
                irma.isCreature.shouldBeTrue()
                human.getZone(ZoneType.Battlefield).cards shouldContain irma
            }
        }
    })

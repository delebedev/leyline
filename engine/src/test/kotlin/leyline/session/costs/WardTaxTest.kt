package leyline.session.costs

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.annotationsOfType
import leyline.testkit.detailInt
import leyline.testkit.firstGameObjectByIid
import leyline.testkit.gameStateMessages
import leyline.testkit.persistentAnnotationsOfType
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/**
 * Ward {2} mana tax: Lightning Bolt targets a permanent with ward, Forge's counter trigger carries the tax as
 * an "unless pays" cost, and the targeting player is asked to pay it as a mana payment they may decline.
 *
 * The payer is the controller Forge dispatched `payCostToPreventEffect` on, not the trigger's controller:
 * paying taps the targeting player's Forests on top of Bolt's Mountain; declining taps only the Mountain.
 */
class WardTaxTest :
    SessionTest({
        fun MatchFlowHarness.reachWardTax(): GREToClientMessage {
            holdNextOptionalAction()
            selectTargets(listOf(ai.battlefield.iid("Sovereign Okinec Ahau")))
            passUntil(maxPasses = 10) { hasOptionalPayment() }.shouldBeTrue()
            return allMessages.last { it.hasPayCostsReq() }
        }

        fun MatchFlowHarness.wardLink(): AnnotationInfo {
            val permanent = ai.battlefield.iid("Sovereign Okinec Ahau")
            val target = allMessages.persistentAnnotationsOfType(AnnotationType.TargetSpec).first { permanent in it.affectedIdsList }
            val link = allMessages.persistentAnnotationsOfType(AnnotationType.TriggeringObject).single()
            val states = allMessages.gameStateMessages()
            // protocol: Ward.triggering-object, Ward.trigger-source, TriggeringObject.born-with-instance
            val birth = states.first { link in it.persistentAnnotationsList }
            assertSoftly {
                birth.annotationsList
                    .any {
                        AnnotationType.AbilityInstanceCreated in it.typeList &&
                            it.affectorId == permanent &&
                            link.affectorId in it.affectedIdsList
                    }.shouldBeTrue()
                allMessages.firstGameObjectByIid(link.affectorId)?.parentId shouldBe permanent
                link.detailInt("source_zone") shouldBe ZoneIds.BATTLEFIELD
                states.flatMap { it.diffDeletedPersistentAnnotationIdsList } shouldNotContain link.id
                link.affectedIdsList shouldContainExactlyInAnyOrder listOf(target.affectorId, permanent)
            }
            return link
        }

        fun MatchFlowHarness.assertWardRetired(link: AnnotationInfo) {
            val retired = allMessages.gameStateMessages().single { link.id in it.diffDeletedPersistentAnnotationIdsList }
            retired.annotationsList
                .any {
                    AnnotationType.AbilityInstanceDeleted in it.typeList && link.affectorId in it.affectedIdsList
                }.shouldBeTrue()
        }

        fun MatchFlowHarness.tappedLands() =
            human
                .getZone(ZoneType.Battlefield)
                .cards
                .filter { it.isTapped }
                .map { it.name }

        session(
            "the tax is a payment the targeting player may decline, and paying it lets Bolt resolve",
            puzzleFile = "test-puzzles/ward-tax.pzl",
        ) {
            castSpellByName("Lightning Bolt").shouldBeTrue()
            val request = reachWardTax()

            // protocol: Ward.tax-prompt, PayCostsReq.resolving-optional, PayCostsReq.resolving-no-yes-no
            assertSoftly {
                request.prompt.promptId shouldBe PromptIds.PAY_COSTS
                request.allowCancel shouldBe AllowCancel.Continue
                request.systemSeatIdsList shouldContainExactly listOf(1)
                request.prompt.parametersList
                    .single { it.parameterName == "Cost" }
                    .stringValue shouldBe "o2"
                request.payCostsReq.manaCostList.sumOf { it.count } shouldBe 2
                request.payCostsReq.autoTapActionsReq.autoTapSolutionsCount shouldBeGreaterThan 0
                allMessages.any { it.hasOptionalActionMessage() }.shouldBeFalse()
                tappedLands() shouldContainExactly listOf("Mountain")
            }

            val sovereign = ai.battlefield.iid("Sovereign Okinec Ahau")
            val link = wardLink()
            val boltTarget =
                allMessages
                    .persistentAnnotationsOfType(AnnotationType.TargetSpec)
                    .single { sovereign in it.affectedIdsList && it.affectorId in link.affectedIdsList }
            respondToOptionalPayment(pay = true)
            assertWardRetired(link)
            val wardRetirement = allMessages.gameStateMessages().single { link.id in it.diffDeletedPersistentAnnotationIdsList }
            wardRetirement.diffDeletedPersistentAnnotationIdsList shouldNotContain boltTarget.id

            val tapped = tappedLands()
            assertSoftly {
                tapped shouldContain "Mountain"
                tapped.count { it == "Forest" } shouldBe 2
                human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContain "Lightning Bolt"
                allMessages
                    .annotationsOfType(AnnotationType.DamageDealt_af5a)
                    .any { sovereign in it.affectedIdsList }
                    .shouldBeTrue()
            }
        }

        session(
            "declining the tax counters Bolt with the Forests untapped and asks nothing again",
            puzzleFile = "test-puzzles/ward-tax.pzl",
        ) {
            castSpellByName("Lightning Bolt").shouldBeTrue()
            reachWardTax()
            val link = wardLink()
            val beforeDecline = messageSnapshot()

            // The harness declines with a CancelActionReq naming the request's game state and no respId.
            respondToOptionalPayment(pay = false)
            assertWardRetired(link)

            val after = messagesSince(beforeDecline)
            val nextState = after.first { it.hasGameStateMessage() }.gameStateMessage
            // protocol: PayCostsReq.continue-decline, PayCostsReq.continue-decline-final
            assertSoftly {
                after.none { it.hasPayCostsReq() }.shouldBeTrue()
                nextState.annotationsList.any { AnnotationType.ResolutionComplete in it.typeList }.shouldBeTrue()
                ai.battlefield.card("Sovereign Okinec Ahau").damage shouldBe 0
                human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContain "Lightning Bolt"
                tappedLands() shouldContain "Mountain"
                tappedLands() shouldNotContain "Forest"
            }
        }

        session(
            "ward links the targeting ability on the stack separately from its source permanent",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Prodigal Pyromancer;Forest;Forest
                humanlibrary=Mountain;Mountain;Mountain
                aibattlefield=Sovereign Okinec Ahau
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            activateAbility("Prodigal Pyromancer").shouldBeTrue()
            reachWardTax()

            val link = wardLink()
            val source = human.battlefield.iid("Prodigal Pyromancer")
            allMessages
                .annotationsOfType(AnnotationType.AbilityInstanceCreated)
                .any {
                    it.affectorId == source && link.affectedIdsList.first() in it.affectedIdsList
                }.shouldBeTrue()
            respondToOptionalPayment(pay = false)
            assertWardRetired(link)
        }
    })

package leyline.session.targeting

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.detailIntList
import leyline.testkit.hasDetail
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

class DistributionReqSessionTest :
    SessionTest({
        session(
            "Arc Lightning allocation resolves uneven damage and updates TargetSpec in place",
            puzzleFile = "data/puzzles/distribution-arc-lightning.pzl",
        ) {
            val merfolkIid = ai.battlefield.iid("Coral Merfolk")
            val lionsIid = ai.battlefield.iid("Savannah Lions")

            castSpellByName("Arc Lightning") shouldBe true
            allMessages.count { it.hasSelectTargetsReq() } shouldBe 1
            selectTargets(listOf(merfolkIid, lionsIid))

            val distributionMessage = allMessages.last { it.hasDistributionReq() }
            val targetOrder = distributionMessage.distributionReq.targetIdsList
            val preTargetSpec =
                allMessages
                    .persistentAnnotationsOfType(AnnotationType.TargetSpec)
                    .last { !it.hasDetail("distributions") }
            val sourceIid = preTargetSpec.affectorId

            assertSoftly {
                // protocol: DistributionReq.prompt, DistributionReq.targets
                distributionMessage.prompt.promptId shouldBe PromptIds.DISTRIBUTE_DAMAGE
                distributionMessage.prompt.parametersList.map { it.parameterName } shouldBe listOf("CardId")
                distributionMessage.prompt.parametersList.map { it.numberValue } shouldBe listOf(sourceIid)
                distributionMessage.distributionReq.minAmount shouldBe 3
                distributionMessage.distributionReq.maxAmount shouldBe 3
                distributionMessage.distributionReq.minPerTarget shouldBe 1
                targetOrder.toSet() shouldBe setOf(merfolkIid, lionsIid)
                distributionMessage.distributionReq.validSelectedTargetIdsList shouldContainExactly targetOrder
                preTargetSpec.affectedIdsList shouldContainExactly targetOrder
                preTargetSpec.detailInt("promptId") shouldBe PromptIds.CHOOSE_ANY_TARGET
            }

            // Uneven allocation: one damage to Coral Merfolk and two to Savannah Lions.
            respondToDistribution(listOf(merfolkIid to 1, lionsIid to 2))

            val expectedDistributions = targetOrder.map(mapOf(merfolkIid to 1, lionsIid to 2)::getValue)
            val targetSpecs = allMessages.persistentAnnotationsOfType(AnnotationType.TargetSpec)
            val postTargetSpec = targetSpecs.last { it.detailIntList("distributions") == expectedDistributions }
            assertSoftly {
                // protocol: DistributionReq.target-spec
                postTargetSpec.id shouldBe preTargetSpec.id
                postTargetSpec.affectorId shouldBe sourceIid
                postTargetSpec.affectedIdsList shouldContainExactly targetOrder
                postTargetSpec.detailIntList("distributions") shouldBe expectedDistributions
            }

            passUntilResolved()
            ai.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContainExactly
                listOf("Coral Merfolk", "Savannah Lions")
        }

        session(
            "triggered divided allocation keeps source identities through Forge resolution",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Gandalf, Spark Starter
                humanbattlefield=Mountain;Mountain;Mountain;Mountain;Mountain;Mountain
                humanlibrary=Mountain
                aibattlefield=Savannah Lions;Grizzly Bears
                ailibrary=Mountain
                """,
        ) {
            castSpellUntilSelectTargetsReq("Gandalf, Spark Starter")

            val gandalfIid = human.battlefield.iid("Gandalf, Spark Starter")
            val lionsIid = ai.battlefield.iid("Savannah Lions")
            val bearsIid = ai.battlefield.iid("Grizzly Bears")

            allMessages.count { it.hasSelectTargetsReq() } shouldBe 1
            selectTargets(listOf(lionsIid, bearsIid))

            val distributionMessage = allMessages.last { it.hasDistributionReq() }
            val targetOrder = distributionMessage.distributionReq.targetIdsList
            val triggerIid = distributionMessage.distributionReq.sourceId
            val promptCardId =
                distributionMessage.prompt.parametersList
                    .single { it.parameterName == "CardId" }
                    .numberValue
            val preTargetSpec =
                allMessages
                    .persistentAnnotationsOfType(AnnotationType.TargetSpec)
                    .last { !it.hasDetail("distributions") }

            assertSoftly {
                distributionMessage.prompt.promptId shouldBe PromptIds.DISTRIBUTE_DAMAGE
                promptCardId shouldBe gandalfIid
                triggerIid shouldBeGreaterThan 0
                triggerIid shouldNotBe gandalfIid
                distributionMessage.distributionReq.sourceId shouldBe triggerIid
                targetOrder.toSet() shouldBe setOf(lionsIid, bearsIid)
                distributionMessage.distributionReq.validSelectedTargetIdsList shouldContainExactly targetOrder
                preTargetSpec.affectorId shouldBe triggerIid
                preTargetSpec.affectedIdsList shouldContainExactly targetOrder
                preTargetSpec.detailInt("promptId") shouldBe PromptIds.CHOOSE_ANY_TARGET
            }

            // Uneven allocation: one damage to Savannah Lions and two to Grizzly Bears.
            respondToDistribution(listOf(lionsIid to 1, bearsIid to 2))

            val expectedDistributions = targetOrder.map(mapOf(lionsIid to 1, bearsIid to 2)::getValue)
            val targetSpecs = allMessages.persistentAnnotationsOfType(AnnotationType.TargetSpec)
            val postTargetSpec = targetSpecs.last { it.detailIntList("distributions") == expectedDistributions }
            assertSoftly {
                // protocol: DistributionReq.target-spec
                postTargetSpec.id shouldBe preTargetSpec.id
                postTargetSpec.affectorId shouldBe triggerIid
                postTargetSpec.affectedIdsList shouldContainExactly targetOrder
                postTargetSpec.detailIntList("distributions") shouldBe expectedDistributions
            }

            passUntilResolved()
            ai.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContainExactly
                listOf("Savannah Lions", "Grizzly Bears")
        }

        session(
            "a recast after a rejected divided cast chooses its targets again",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Ghired's Belligerence
                humanbattlefield=Mountain;Mountain;Mountain;Mountain;Mountain;Mountain
                humanlibrary=Mountain
                aibattlefield=Savannah Lions;Grizzly Bears;Coral Merfolk
                ailibrary=Mountain
                """,
        ) {
            val lionsIid = ai.battlefield.iid("Savannah Lions")
            val bearsIid = ai.battlefield.iid("Grizzly Bears")
            val merfolkIid = ai.battlefield.iid("Coral Merfolk")

            // X=1 cannot be divided among three targets: Forge rejects the cast and
            // returns the card to hand.
            nextNumericInput(1)
            castSpellUntilSelectTargetsReq("Ghired's Belligerence")
            selectTargets(listOf(lionsIid, bearsIid, merfolkIid))
            human.getZone(ZoneType.Hand).cards.map { it.name } shouldContainExactly
                listOf("Ghired's Belligerence")

            // The recast must ask for targets again, not reuse the rejected cast's targets
            // with no damage division.
            val promptsBefore = allMessages.count { it.hasSelectTargetsReq() }
            nextNumericInput(2)
            castSpellByName("Ghired's Belligerence") shouldBe true
            allMessages.count { it.hasSelectTargetsReq() } shouldBeGreaterThan promptsBefore
            selectTargets(listOf(lionsIid, merfolkIid))

            passUntilResolved()
            ai.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContainExactly
                listOf("Savannah Lions", "Coral Merfolk")
        }
    })

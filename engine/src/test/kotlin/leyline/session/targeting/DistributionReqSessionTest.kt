package leyline.session.targeting

import forge.game.card.CounterEnumType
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
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

class DistributionReqSessionTest :
    SessionTest({
        val lathielPuzzle =
            """
            ActivePlayer=Human
            ActivePhase=Main2
            HumanLife=20
            AILife=20

            humanhand=Sacred Nectar
            humanbattlefield=Lathiel, the Bounteous Dawn;Grizzly Bears;Plains;Plains
            humanlibrary=Plains;Plains
            aibattlefield=Giant Spider
            ailibrary=Island;Island
            """.trimIndent()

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
            "an uneven split of fewer counters than the maximum puts every counter",
            puzzle = lathielPuzzle,
        ) {
            val bears = human.battlefield.card("Grizzly Bears")
            val spider = ai.battlefield.card("Giant Spider")
            val bearsIid = human.battlefield.iid("Grizzly Bears")
            val spiderIid = ai.battlefield.iid("Giant Spider")

            // Gain 4 life, then Lathiel's end step trigger may distribute up to 4 counters.
            castSpellByName("Sacred Nectar") shouldBe true
            passUntil { allMessages.lastOrNull()?.hasSelectTargetsReq() == true } shouldBe true

            // Choose 3 of the 4: two targets and three counters need a split.
            nextNumericInput(3)
            selectTargets(listOf(bearsIid, spiderIid))
            val distribution = allMessages.last { it.hasDistributionReq() }.distributionReq
            assertSoftly {
                distribution.minAmount shouldBe 3
                distribution.maxAmount shouldBe 3
                distribution.minPerTarget shouldBe 1
                distribution.targetIdsList.toSet() shouldBe setOf(bearsIid, spiderIid)
            }

            respondToDistribution(listOf(bearsIid to 2, spiderIid to 1))
            passUntil { bears.getCounters(CounterEnumType.P1P1) > 0 } shouldBe true
            assertSoftly {
                bears.getCounters(CounterEnumType.P1P1) shouldBe 2
                spider.getCounters(CounterEnumType.P1P1) shouldBe 1
            }
        }

        session(
            "the counter count and its split name the trigger on the stack, not the card",
            puzzle = lathielPuzzle,
        ) {
            val lathielIid = human.battlefield.iid("Lathiel, the Bounteous Dawn")
            val bearsIid = human.battlefield.iid("Grizzly Bears")
            val spiderIid = ai.battlefield.iid("Giant Spider")

            castSpellByName("Sacred Nectar") shouldBe true
            passUntil { allMessages.lastOrNull()?.hasSelectTargetsReq() == true } shouldBe true
            holdNextNumericInput()
            selectTargets(listOf(bearsIid, spiderIid))
            val numeric = allMessages.last { it.hasNumericInputReq() }
            val triggerIid = numeric.numericInputReq.sourceId
            val trigger =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.gameObjectsList }
                    .last { it.instanceId == triggerIid }
            respondToNumericInput(3)
            val distribution = allMessages.last { it.hasDistributionReq() }

            assertSoftly {
                // protocol: NumericInputReq.cost-x, NumericInputReq.source-card
                triggerIid shouldNotBe lathielIid
                trigger.type shouldBe GameObjectType.Ability
                trigger.parentId shouldBe lathielIid
                trigger.grpId shouldBeGreaterThan 0
                numeric.prompt.parametersList.map { it.parameterName to it.numberValue } shouldBe listOf("CardId" to lathielIid)
                // DistributionReq.prompt: the split names the same trigger.
                distribution.distributionReq.sourceId shouldBe triggerIid
                distribution.prompt.parametersList.map { it.parameterName to it.numberValue } shouldBe listOf("CardId" to lathielIid)
            }
        }

        session(
            "one counter per target below the maximum is asked with its only split",
            puzzle = lathielPuzzle,
        ) {
            val bears = human.battlefield.card("Grizzly Bears")
            val spider = ai.battlefield.card("Giant Spider")

            castSpellByName("Sacred Nectar") shouldBe true
            passUntil { allMessages.lastOrNull()?.hasSelectTargetsReq() == true } shouldBe true
            val bearsIid = human.battlefield.iid("Grizzly Bears")
            val spiderIid = ai.battlefield.iid("Giant Spider")

            // Choose 2 of the 4 for two targets: each gets one, and the request still comes.
            nextNumericInput(2)
            selectTargets(listOf(bearsIid, spiderIid))
            val distribution = allMessages.last { it.hasDistributionReq() }.distributionReq
            respondToDistribution(listOf(bearsIid to 1, spiderIid to 1))
            passUntil { bears.getCounters(CounterEnumType.P1P1) > 0 } shouldBe true
            assertSoftly {
                // protocol: DistributionReq.determined
                distribution.minAmount shouldBe 2
                distribution.maxAmount shouldBe 2
                distribution.minPerTarget shouldBe 1
                bears.getCounters(CounterEnumType.P1P1) shouldBe 1
                spider.getCounters(CounterEnumType.P1P1) shouldBe 1
            }
        }

        session(
            "Inferno Titan's trigger with one target asks for its division and deals all three to it",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Inferno Titan
                humanbattlefield=Mountain;Mountain;Mountain;Mountain;Mountain;Mountain
                humanlibrary=Mountain
                aibattlefield=Centaur Courser
                ailibrary=Mountain
                """,
        ) {
            castSpellUntilSelectTargetsReq("Inferno Titan")
            val courserIid = ai.battlefield.iid("Centaur Courser")
            selectTargets(listOf(courserIid))
            val request = allMessages.last { it.hasDistributionReq() }
            val distribution = request.distributionReq
            val preTargetSpec =
                allMessages
                    .persistentAnnotationsOfType(AnnotationType.TargetSpec)
                    .last { !it.hasDetail("distributions") }
            assertSoftly {
                // protocol: DistributionReq.determined, DistributionReq.prompt, DistributionReq.targets
                request.prompt.promptId shouldBe PromptIds.DISTRIBUTE_DAMAGE
                distribution.targetIdsList shouldContainExactly listOf(courserIid)
                distribution.validSelectedTargetIdsList shouldContainExactly listOf(courserIid)
                distribution.minAmount shouldBe 3
                distribution.maxAmount shouldBe 3
                distribution.minPerTarget shouldBe 1
                preTargetSpec.affectedIdsList shouldContainExactly listOf(courserIid)
                ai.battlefield.card("Centaur Courser").damage shouldBe 0
            }

            respondToDistribution(listOf(courserIid to 3))
            val postTargetSpec =
                allMessages
                    .persistentAnnotationsOfType(AnnotationType.TargetSpec)
                    .last { it.detailIntList("distributions") == listOf(3) }
            passUntilResolved()
            assertSoftly {
                // protocol: DistributionReq.target-spec
                postTargetSpec.id shouldBe preTargetSpec.id
                ai.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContainExactly listOf("Centaur Courser")
            }
        }

        session(
            "Synchronized Charge on two creatures asks once for its one-each split",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Synchronized Charge
                humanbattlefield=Forest;Forest;Grizzly Bears;Centaur Courser
                humanlibrary=Forest
                ailibrary=Forest
                """,
        ) {
            val bears = human.battlefield.card("Grizzly Bears")
            val courser = human.battlefield.card("Centaur Courser")
            val bearsIid = human.battlefield.iid("Grizzly Bears")
            val courserIid = human.battlefield.iid("Centaur Courser")
            castSpellUntilSelectTargetsReq("Synchronized Charge")
            selectTargets(listOf(bearsIid, courserIid))
            val distribution = allMessages.last { it.hasDistributionReq() }.distributionReq
            assertSoftly {
                // protocol: DistributionReq.determined
                allMessages.count { it.hasDistributionReq() } shouldBe 1
                distribution.targetIdsList.toSet() shouldBe setOf(bearsIid, courserIid)
                distribution.minAmount shouldBe 2
                distribution.maxAmount shouldBe 2
                distribution.minPerTarget shouldBe 1
            }
            respondToDistribution(listOf(bearsIid to 1, courserIid to 1))
            passUntilResolved()
            assertSoftly {
                bears.getCounters(CounterEnumType.P1P1) shouldBe 1
                courser.getCounters(CounterEnumType.P1P1) shouldBe 1
            }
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
            respondToDistribution(listOf(lionsIid to 1, merfolkIid to 1))

            passUntilResolved()
            ai.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContainExactly
                listOf("Savannah Lions", "Coral Merfolk")
        }
    })

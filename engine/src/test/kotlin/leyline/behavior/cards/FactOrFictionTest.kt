package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import leyline.copilot.DefaultDecisions
import leyline.game.codes.DetailKeys
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.tooling.simclient.SimDecisionSubmitter
import leyline.tooling.simclient.SimPromptResponseValue
import leyline.tooling.simclient.SimSubmitResult
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GroupType
import wotc.mtgo.gre.external.messaging.Messages.GroupingContext
import forge.game.zone.ZoneType as ForgeZoneType
import wotc.mtgo.gre.external.messaging.Messages.ZoneType as GreZoneType

/**
 * Fact or Fiction cast by the human: the AI separates the revealed cards and the
 * caster answers one two-option pile choice. The chosen pile goes to hand and the
 * other to the graveyard; the choice is not asked again.
 */
class FactOrFictionTest :
    SessionTest({

        session(
            "Fact or Fiction: caster chooses one of the separated piles once",
            puzzleFile = "data/puzzles/fact-or-fiction.pzl",
        ) {
            val revealed = setOf("Lightning Bolt", "Counterspell", "Negate", "Brainstorm", "Ponder")
            val req = castSpellUntilSelectNReq("Fact or Fiction")
            val labels =
                allMessages
                    .last { it.hasSelectNReq() }
                    .selectNReq.prompt.parametersList
                    .map { it.stringValue }

            assertSoftly {
                req.idsList shouldHaveSize 2
                req.minSel shouldBe 1
                req.maxSel shouldBe 1
                labels shouldHaveSize 2
                labels[0] shouldStartWith "Pile 1:"
                labels[1] shouldStartWith "Pile 2:"
            }

            fun pileCards(label: String): List<String> =
                label
                    .substringAfter(": ")
                    .split(", ")
                    .filter { it in revealed }
            val chosen = pileCards(labels[1])
            val unchosen = pileCards(labels[0])
            (chosen + unchosen) shouldContainExactlyInAnyOrder revealed

            val selectNBefore = allMessages.count { it.hasSelectNReq() }
            respondToSelectN(listOf(req.idsList[1]))
            passUntilResolved()

            assertSoftly {
                allMessages.count { it.hasSelectNReq() } shouldBe selectNBefore
                human
                    .getZone(ZoneType.Hand)
                    .cards
                    .map { it.name }
                    .filter { it in revealed } shouldContainExactlyInAnyOrder chosen
                human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContainExactlyInAnyOrder
                    unchosen + "Fact or Fiction"
                // The player's own pick is published, so the separating opponent sees it (CR 700.3).
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.annotationsList }
                    .filter { AnnotationType.ChoiceResult in it.typeList }
                    .onEach { it.affectedIdsList shouldBe listOf(1) } shouldHaveSize chosen.size
            }
        }

        session(
            "Fact or Fiction: choosing the empty pile publishes one empty-pile row",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Fact or Fiction
                humanbattlefield=Island;Island;Island;Island
                humanlibrary=Lightning Bolt
                aibattlefield=Plains
                ailibrary=Plains;Plains;Plains
                """.trimIndent(),
        ) {
            // One revealed card leaves one pile empty, whichever way it is separated.
            val req = castSpellUntilSelectNReq("Fact or Fiction")
            val labels =
                allMessages
                    .last { it.hasSelectNReq() }
                    .selectNReq.prompt.parametersList
                    .map { it.stringValue }
            val empty = labels.indexOfFirst { "Lightning Bolt" !in it }
            respondToSelectN(listOf(req.idsList[empty]))
            passUntilResolved()

            val rows =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.annotationsList }
                    .filter { AnnotationType.ChoiceResult in it.typeList }
            assertSoftly {
                human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContain "Lightning Bolt"
                rows.map { it.detailInt(DetailKeys.CHOICE_VALUE) } shouldBe listOf(-1)
                rows.single().affectedIdsList shouldBe listOf(1)
            }
        }

        session(
            "Fact or Fiction: the player separates the AI caster's revealed cards into two piles",
            puzzleFile = "data/puzzles/fact-or-fiction-ai-caster.pzl",
        ) {
            val revealed = setOf("Lightning Bolt", "Counterspell", "Negate", "Brainstorm", "Ponder")
            passUntil { allMessages.any { it.hasGroupReq() } }
            allMessages.any { it.hasGroupReq() }.shouldBeTrue()
            val message = allMessages.last { it.hasGroupReq() }
            val req = message.groupReq
            val visible =
                allMessages
                    .takeWhile { it !== message }
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.gameObjectsList }
                    .filter { it.grpId != 0 }
                    .map { it.instanceId }
                    .toSet()
            val names =
                req.instanceIdsList.associateWith { id ->
                    ai
                        .getZone(ForgeZoneType.Library)
                        .cards
                        .single {
                            bridge.instanceId(it) ==
                                id
                        }.name
                }

            assertSoftly {
                message.systemSeatIdsList shouldBe listOf(1)
                message.allowCancel shouldBe AllowCancel.No_a526
                req.groupType shouldBe GroupType.Arbitrary
                req.context shouldBe GroupingContext.None_a0f6
                req.groupSpecsList shouldHaveSize 2
                message.prompt.promptId shouldBe PromptIds.GROUP_PILES
                req.groupSpecsList.forEach {
                    it.lowerBound shouldBe 0
                    it.upperBound shouldBe Int.MAX_VALUE
                    it.zoneType shouldBe GreZoneType.None_a5ce
                    it.isFacedown shouldBe false
                }
                names.values shouldContainExactlyInAnyOrder revealed
                visible.containsAll(req.instanceIdsList) shouldBe true
            }

            val pile1 = req.instanceIdsList.take(2)
            val pile2 = req.instanceIdsList.drop(2)
            respondToGroupReq(awayInstanceIds = pile2, allInstanceIds = req.instanceIdsList)
            passUntil { game().stackZone.isEmpty }.shouldBeTrue()

            val aiHand =
                ai
                    .getZone(ForgeZoneType.Hand)
                    .cards
                    .map { it.name }
                    .filter { it in revealed }
            val aiGraveyard = ai.getZone(ForgeZoneType.Graveyard).cards.map { it.name }
            val piles = listOf(pile1.map(names::getValue), pile2.map(names::getValue))
            // The separating player is shown the AI's chosen pile (CR 700.3).
            val chosenPile = listOf(pile1, pile2).single { pile -> pile.map(names::getValue).toSet() == aiHand.toSet() }
            val choiceRows =
                allMessages
                    .filter { it.hasGameStateMessage() && 1 in it.systemSeatIdsList }
                    .flatMap { it.gameStateMessage.annotationsList }
                    .filter { AnnotationType.ChoiceResult in it.typeList }
            assertSoftly {
                piles.any { it.toSet() == aiHand.toSet() && it.size == aiHand.size } shouldBe true
                (aiHand + aiGraveyard.filter { it in revealed }) shouldContainExactlyInAnyOrder revealed
                aiGraveyard shouldContain "Fact or Fiction"
                choiceRows.map { it.detailInt(DetailKeys.CHOICE_VALUE) } shouldContainExactlyInAnyOrder chosenPile
                choiceRows.forEach { it.affectedIdsList shouldBe listOf(2) }
            }
        }

        session(
            "Death or Glory: the caster separates their own graveyard creatures into two piles",
            puzzleFile = "data/puzzles/death-or-glory-self-separation.pzl",
        ) {
            val creatures = setOf("Grizzly Bears", "Savannah Lions", "Hill Giant")
            val req = castSpellUntilGroupReq("Death or Glory")
            val names =
                req.instanceIdsList.associateWith { id ->
                    human
                        .getZone(ForgeZoneType.Graveyard)
                        .cards
                        .single {
                            bridge.instanceId(it) ==
                                id
                        }.name
                }

            assertSoftly {
                allMessages.last { it.hasGroupReq() }.systemSeatIdsList shouldBe listOf(1)
                req.groupType shouldBe GroupType.Arbitrary
                req.context shouldBe GroupingContext.None_a0f6
                req.groupSpecsList shouldHaveSize 2
                names.values shouldContainExactlyInAnyOrder creatures
            }

            val pile1 = req.instanceIdsList.take(1).map(names::getValue)
            val pile2 = req.instanceIdsList.drop(1).map(names::getValue)
            respondToGroupReq(awayInstanceIds = req.instanceIdsList.drop(1), allInstanceIds = req.instanceIdsList)
            passUntil { game().stackZone.isEmpty }.shouldBeTrue()

            val exiled =
                human
                    .getZone(ForgeZoneType.Exile)
                    .cards
                    .map { it.name }
                    .filter { it in creatures }
            val returned =
                human
                    .getZone(ForgeZoneType.Battlefield)
                    .cards
                    .map { it.name }
                    .filter { it in creatures }
            assertSoftly {
                listOf(pile1 to pile2, pile2 to pile1).any { (gone, back) ->
                    gone.sorted() == exiled.sorted() && back.sorted() == returned.sorted()
                } shouldBe true
            }
        }

        session(
            "Death or Glory: a simclient piles answer separates the piles and retires the request",
            puzzleFile = "data/puzzles/death-or-glory-self-separation.pzl",
        ) {
            val req = castSpellUntilGroupReq("Death or Glory")
            val groupRequests = allMessages.count { it.hasGroupReq() }
            val bears = human.graveyard.iid("Grizzly Bears")
            val decision = DefaultDecisions.pileRows(req, listOf(bears))

            SimDecisionSubmitter(this).submit(SimPromptResponseValue.Decision(decision)) shouldBe SimSubmitResult.Submitted
            passUntil { game().stackZone.isEmpty }.shouldBeTrue()

            // The opponent picks the pile to exile; the probes name each zone's contents on a miss.
            val bearsExiled = human.getZone(ForgeZoneType.Exile).cards.any { it.name == "Grizzly Bears" }
            val gone = if (bearsExiled) human.exile else human.battlefield
            val back = if (bearsExiled) human.battlefield else human.exile
            assertSoftly {
                allMessages.count { it.hasGroupReq() } shouldBe groupRequests
                gone.card("Grizzly Bears")
                back.card("Savannah Lions")
                back.card("Hill Giant")
            }
        }
    })

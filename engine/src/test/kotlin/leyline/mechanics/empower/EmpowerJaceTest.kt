package leyline.mechanics.empower

import forge.game.card.Card
import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.codes.DetailKeys
import leyline.testkit.FixturePinned
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.allGameObjects
import leyline.testkit.annotationsOfType
import leyline.testkit.detailInt
import leyline.testkit.gameStateMessages
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CardColor
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.IdType
import wotc.mtgo.gre.external.messaging.Messages.SelectionContext
import wotc.mtgo.gre.external.messaging.Messages.SubType

/**
 * Empower Jace (CR 701.71): the Jace planeswalker token, its creation lineage, its loyalty
 * counters, and its two loyalty abilities.
 */
@FixturePinned
class EmpowerJaceTest :
    SessionTest({
        session(
            "a spell creates a blue Jace token once, later empowers add loyalty, and both loyalty abilities resolve",
            turns = 5,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Academic Ascent;Academic Ascent;Island
                humanbattlefield=Plains;Plains;Plains;Plains;Grizzly Bears
                humanlibrary=Island;Island;Island;Island;Island;Island;Island;Island
                ailibrary=Forest;Forest;Forest;Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val bearsIid = human.battlefield.iid("Grizzly Bears")

            val firstCast = messageSnapshot()
            castSpellByName("Academic Ascent").shouldBeTrue()
            val spellIid = bridge.instanceId(game().stackZone.cards.single { it.name == "Academic Ascent" })
            selectTargets(listOf(bearsIid))
            passUntilResolved()
            val firstEmpower = messagesSince(firstCast)

            val jace = human.battlefield.card(JACE_TOKEN)
            val jaceIid = human.battlefield.iid(JACE_TOKEN)
            val created = firstEmpower.annotationsOfType(AnnotationType.TokenCreated)
            val jaceObject = firstEmpower.lastObject(jaceIid)
            val loyalty = firstEmpower.persistentAnnotationsOfType(AnnotationType.LoyaltyActivationsRemaining).single()
            assertSoftly {
                // protocol: Token.created
                created.map { it.affectedIdsList } shouldContainExactly listOf(listOf(jaceIid))
                // protocol: EmpowerJace.creation-affector
                created.single().affectorId shouldBe spellIid
                firstEmpower.annotationsOfType(AnnotationType.ResolutionStart).map { it.affectorId } shouldContain spellIid
                // protocol: EmpowerJace.parent
                jaceObject.parentId shouldBe created.single().affectorId
                // protocol: EmpowerJace.token-identity
                jaceObject.type shouldBe GameObjectType.Token
                jaceObject.grpId shouldBe JACE_TOKEN_GRP_ID
                jaceObject.overlayGrpId shouldBe JACE_TOKEN_GRP_ID
                jaceObject.cardTypesList shouldContainExactly listOf(CardType.Planeswalker)
                jaceObject.subtypesList shouldContainExactly listOf(SubType.Jace)
                jaceObject.colorList shouldContainExactly listOf(CardColor.Blue_a3b0)
                // protocol: EmpowerJace.token-abilities
                jaceObject.uniqueAbilitiesList.map { it.grpId } shouldContainExactly listOf(JACE_MINUS_ONE, JACE_MINUS_THREE)
                jaceObject.loyalty.value shouldBe 2
                jace.getCounters(CounterEnumType.LOYALTY) shouldBe 2
                firstEmpower.lastObject(bearsIid).colorList shouldContainExactly listOf(CardColor.Green_a3b0)
            }

            val secondCast = messageSnapshot()
            castSpellByName("Academic Ascent").shouldBeTrue()
            selectTargets(listOf(bearsIid))
            passUntilResolved()
            val secondEmpower = messagesSince(secondCast)
            assertSoftly {
                // protocol: EmpowerJace.existing-token
                secondEmpower.annotationsOfType(AnnotationType.TokenCreated).shouldBeEmpty()
                secondEmpower.annotationsOfType(AnnotationType.CounterAdded).map { it.affectedIdsList } shouldContain listOf(jaceIid)
                secondEmpower.lastObject(jaceIid).parentId shouldBe spellIid
                jaceTokens(human.getZone(ZoneType.Battlefield).cards) shouldHaveSize 1
                human.battlefield.iid(JACE_TOKEN) shouldBe jaceIid
                jace.getCounters(CounterEnumType.LOYALTY) shouldBe 4
            }

            val minusOne = JACE_MINUS_ONE
            val minusThree = JACE_MINUS_THREE
            offeredActivations(jaceIid).map { it.abilityGrpId } shouldContainExactlyInAnyOrder listOf(minusOne, minusThree)
            submitAction(offeredActivations(jaceIid).single { it.abilityGrpId == minusOne })
            passUntil(maxPasses = 5) { latestMessage { it.hasGroupReq() } != null }.shouldBeTrue()
            val surveilled = latestMessage { it.hasGroupReq() }.shouldNotBeNull()
            respondToGroupReq(emptyList(), surveilled.groupReq.instanceIdsList)
            passUntilResolved()
            // The surveil choice is answered during resolution, so an offer after it follows the resolved stack.
            val surveilIndex = allMessages.indexOfLast { it.hasGroupReq() }
            passUntil(maxPasses = 5) {
                game().stack.isEmpty && allMessages.indexOfLast { it.hasActionsAvailableReq() } > surveilIndex
            }.shouldBeTrue()
            assertSoftly {
                phase() shouldBe "MAIN1"
                jace.getCounters(CounterEnumType.LOYALTY) shouldBe 3
                offeredActions().map { it.actionType } shouldContain ActionType.Play_add3
                offeredActivations(jaceIid).shouldBeEmpty()
            }

            val nextTurnStart = messageSnapshot()
            passUntilTurn(2, maxPasses = 60)
            // protocol: LoyaltyActivationsRemaining.new-turn
            val nextTurn =
                messagesSince(nextTurnStart)
                    .gameStateMessages()
                    .first { gsm -> gsm.annotationsList.any { AnnotationType.NewTurnStarted in it.typeList } }
            val refreshed = nextTurn.persistentAnnotationsList.single { AnnotationType.LoyaltyActivationsRemaining in it.typeList }
            assertSoftly {
                refreshed.id shouldNotBe loyalty.id
                refreshed.affectedIdsList shouldContainExactly listOf(jaceIid)
                refreshed.detailInt(DetailKeys.ACTIVATIONS_REMAINING) shouldBe 1
            }

            passUntilTurn(3, maxPasses = 60)
            passUntil(maxPasses = 10) { offeredActivations(jaceIid).isNotEmpty() }.shouldBeTrue()
            val controllerTurn =
                messagesSince(nextTurnStart)
                    .gameStateMessages()
                    .single { gsm -> refreshed.id in gsm.diffDeletedPersistentAnnotationIdsList }
            controllerTurn.turnInfo.turnNumber shouldBe 3
            val reissued = controllerTurn.persistentAnnotationsList.single { AnnotationType.LoyaltyActivationsRemaining in it.typeList }
            assertSoftly {
                reissued.id shouldNotBe refreshed.id
                reissued.affectedIdsList shouldContainExactly listOf(jaceIid)
                reissued.detailInt(DetailKeys.ACTIVATIONS_REMAINING) shouldBe 1
            }
            val handBefore = human.getZone(ZoneType.Hand).cards.size
            val minusThreeStart = messageSnapshot()
            submitAction(offeredActivations(jaceIid).single { it.abilityGrpId == minusThree })
            passUntilResolved()
            assertSoftly {
                human.getZone(ZoneType.Hand).cards.size shouldBe handBefore + 1
                jaceTokens(human.getZone(ZoneType.Battlefield).cards).shouldBeEmpty()
                messagesSince(minusThreeStart)
                    .annotationsOfType(AnnotationType.TokenDeleted)
                    .map { it.affectedIdsList.single() } shouldHaveSize 1
            }
        }

        session(
            "a battlefield source and a graveyard source empower the same Jace token",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humangraveyard=Campus Crier
                humanbattlefield=Inspired Tethermage;Island;Island;Island;Island;Island;Island;Plains
                humanlibrary=Island;Island;Island;Island
                ailibrary=Forest;Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val start = messageSnapshot()
            activateAbility("Inspired Tethermage").shouldBeTrue()
            passUntilResolved()
            val jace = human.battlefield.card(JACE_TOKEN)
            val jaceIid = human.battlefield.iid(JACE_TOKEN)
            jace.getCounters(CounterEnumType.LOYALTY) shouldBe 2

            activateAbilityFromGraveyard("Campus Crier").shouldBeTrue()
            passUntilResolved()
            val messages = messagesSince(start)
            val created = messages.annotationsOfType(AnnotationType.TokenCreated)
            assertSoftly {
                created.map { it.affectedIdsList } shouldContainExactly listOf(listOf(jaceIid))
                created.single().affectorId shouldNotBe 0
                // protocol: EmpowerJace.parent
                messages.lastObject(jaceIid).parentId shouldBe created.single().affectorId
                messages.lastObject(jaceIid).colorList shouldContainExactly listOf(CardColor.Blue_a3b0)
                jaceTokens(human.getZone(ZoneType.Battlefield).cards) shouldHaveSize 1
                jace.getCounters(CounterEnumType.LOYALTY) shouldBe 4
                human.exile.card("Campus Crier")
            }
        }

        session(
            "a triggered empower names the trigger as the token's parent in every GSM",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Keeper of the Quiet Hour;Academic Ascent
                humanbattlefield=Plains;Plains;Plains;Plains;Plains;Grizzly Bears
                humanlibrary=Island;Island;Island;Island
                ailibrary=Forest;Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val start = messageSnapshot()
            castSpellByName("Keeper of the Quiet Hour").shouldBeTrue()
            passUntil(maxPasses = 10) {
                game().stack.isEmpty && human.getZone(ZoneType.Battlefield).cards.any { it.name == JACE_TOKEN }
            }.shouldBeTrue()
            val jaceIid = human.battlefield.iid(JACE_TOKEN)
            val creation = messagesSince(start)
            val created = creation.annotationsOfType(AnnotationType.TokenCreated).single()

            val laterStart = messageSnapshot()
            castSpellByName("Academic Ascent").shouldBeTrue()
            selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
            passUntilResolved()
            assertSoftly {
                created.affectedIdsList shouldContainExactly listOf(jaceIid)
                creation.annotationsOfType(AnnotationType.ResolutionStart).map { it.affectorId } shouldContain created.affectorId
                // protocol: EmpowerJace.parent
                creation.lastObject(jaceIid).parentId shouldBe created.affectorId
                messagesSince(laterStart).lastObject(jaceIid).parentId shouldBe created.affectorId
            }
        }

        session(
            "with two Jace tokens the player chooses which one gets the loyalty counters",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Academic Ascent;Academic Ascent;Mythos of Illuna
                humanbattlefield=Oath of Gideon;Plains;Plains;Plains;Plains;Island;Island;Island;Island;Grizzly Bears
                humanlibrary=Island;Island;Island;Island
                ailibrary=Forest;Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val bearsIid = human.battlefield.iid("Grizzly Bears")
            castSpellByName("Academic Ascent").shouldBeTrue()
            selectTargets(listOf(bearsIid))
            resolveOrderingReplacements()
            val original = human.battlefield.card(JACE_TOKEN)
            val originalIid = human.battlefield.iid(JACE_TOKEN)

            val copyStart = messageSnapshot()
            castSpellByName("Mythos of Illuna").shouldBeTrue()
            selectTargets(listOf(originalIid))
            resolveOrderingReplacements()
            val copy = jaceTokens(human.getZone(ZoneType.Battlefield).cards).single { it.id != original.id }
            val copyIid = bridge.instanceId(copy)
            assertSoftly {
                messagesSince(copyStart).annotationsOfType(AnnotationType.TokenCreated).map { it.affectedIdsList } shouldContainExactly
                    listOf(listOf(copyIid))
                original.getCounters(CounterEnumType.LOYALTY) shouldBe 3
                copy.getCounters(CounterEnumType.LOYALTY) shouldBe 1
            }

            val choiceStart = messageSnapshot()
            castSpellByName("Academic Ascent").shouldBeTrue()
            selectTargets(listOf(bearsIid))
            passUntil(maxPasses = 5) { messagesSince(choiceStart).any { it.offersBoth(originalIid, copyIid) } }.shouldBeTrue()
            val choice = messagesSince(choiceStart).last { it.offersBoth(originalIid, copyIid) }
            withClue(choice.toString()) {
                choice.hasSelectNReq().shouldBeTrue()
            }
            respondToSelectN(listOf(copyIid))
            passUntilResolved()
            assertSoftly {
                messagesSince(choiceStart).annotationsOfType(AnnotationType.TokenCreated).shouldBeEmpty()
                original.getCounters(CounterEnumType.LOYALTY) shouldBe 3
                copy.getCounters(CounterEnumType.LOYALTY) shouldBe 3
            }
        }

        session(
            "recruit announces its Human Soldier token with its color",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Celebrate the Mountain-king;Grizzly Bears
                humanbattlefield=Plains;Plains;Plains;Plains
                humanlibrary=Island;Island;Island;Island
                ailibrary=Forest;Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val start = messageSnapshot()
            castSpellByName("Celebrate the Mountain-king").shouldBeTrue()
            passUntil(maxPasses = 20) {
                // The trigger-order request is left to the harness, which lets the game order it.
                val pendingDiscard = latestMessage { it.hasSelectNReq() && it.selectNReq.context != SelectionContext.TriggeredAbility_c799 }
                if (pendingDiscard != null && human.getZone(ZoneType.Hand).cards.any { it.name == "Grizzly Bears" }) {
                    respondToSelectN(listOf(human.hand.iid("Grizzly Bears")))
                }
                human.getZone(ZoneType.Battlefield).cards.any { it.name == SOLDIER_TOKEN } && game().stack.isEmpty
            }.shouldBeTrue()
            val soldierIid = human.battlefield.iid(SOLDIER_TOKEN)
            val messages = messagesSince(start)
            assertSoftly {
                withClue("the simultaneous triggers were offered for ordering once and ordered automatically") {
                    messages.count { it.hasSelectNReq() && it.selectNReq.context == SelectionContext.TriggeredAbility_c799 } shouldBe 1
                    messages.none { it.type == GREMessageType.IllegalRequest } shouldBe true
                }
                messages.annotationsOfType(AnnotationType.TokenCreated).map { it.affectedIdsList } shouldContainExactly
                    listOf(listOf(soldierIid))
                messages.lastObject(soldierIid).colorList shouldContainExactly listOf(CardColor.White_a3b0)
            }
        }

        session(
            "an ordinary token effect announces each token once; colorless tokens stay colorless",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Raise the Alarm;Strike It Rich
                humanbattlefield=Plains;Plains;Mountain
                humanlibrary=Island;Island;Island;Island
                ailibrary=Forest;Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val start = messageSnapshot()
            castSpellByName("Raise the Alarm").shouldBeTrue()
            passUntilResolved()
            castSpellByName("Strike It Rich").shouldBeTrue()
            passUntilResolved()
            val messages = messagesSince(start)
            val soldierIids =
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { it.isToken && it.isCreature }
                    .map { bridge.instanceId(it) }
            val treasureIid = human.battlefield.iid("Treasure Token")
            assertSoftly {
                soldierIids shouldHaveSize 2
                messages.annotationsOfType(AnnotationType.TokenCreated).map { it.affectedIdsList.single() } shouldContainExactlyInAnyOrder
                    soldierIids + treasureIid
                soldierIids.forEach { messages.lastObject(it).colorList shouldContainExactly listOf(CardColor.White_a3b0) }
                messages.lastObject(treasureIid).colorList.shouldBeEmpty()
                messages.annotationsOfType(AnnotationType.TokenCreated).forEach { created ->
                    messages.lastObject(created.affectedIdsList.single()).parentId shouldBe created.affectorId
                }
            }
        }
    })

private const val JACE_TOKEN = "Jace Token"
private const val JACE_TOKEN_GRP_ID = 106555
private const val JACE_MINUS_ONE = 208424
private const val JACE_MINUS_THREE = 208425
private const val SOLDIER_TOKEN = "Human Soldier Token"

private fun jaceTokens(cards: Iterable<Card>): List<Card> = cards.filter { it.isToken && it.type.hasSubtype("Jace") }

private fun List<GREToClientMessage>.lastObject(iid: Int): GameObjectInfo =
    allGameObjects().lastOrNull { it.instanceId == iid }.shouldNotBeNull()

private fun MatchFlowHarness.latestMessage(predicate: (GREToClientMessage) -> Boolean): GREToClientMessage? {
    val index = allMessages.indexOfLast(predicate)
    if (index < 0) return null
    return allMessages[index].takeIf { allMessages.drop(index + 1).none { it.hasActionsAvailableReq() } }
}

private fun MatchFlowHarness.offeredActions(): List<Action> =
    allMessages
        .lastOrNull { it.hasActionsAvailableReq() }
        ?.actionsAvailableReq
        ?.actionsList
        .orEmpty()

private fun MatchFlowHarness.offeredActivations(iid: Int): List<Action> =
    offeredActions().filter { it.actionType == ActionType.Activate_add3 && it.instanceId == iid }

/**
 * Resolve the stack, ordering replacement effects as offered. A planeswalker token entering under Oath of
 * Gideon has two replacement effects on its entry: the token's zero loyalty and Oath's extra counter.
 */
private fun MatchFlowHarness.resolveOrderingReplacements() {
    passUntil(maxPasses = 10) {
        latestMessage { it.hasSelectNReq() }
            ?.takeIf { it.selectNReq.idType == IdType.PromptParameterIndex }
            ?.let { respondToSelectN(listOf(it.selectNReq.idsList.first())) }
        game().stack.isEmpty && !bridge.hasPendingNonActionInteraction()
    }.shouldBeTrue()
}

private fun GREToClientMessage.offersBoth(
    first: Int,
    second: Int,
): Boolean =
    (hasSelectNReq() && selectNReq.idsList.containsAll(listOf(first, second))) ||
        (
            hasSelectTargetsReq() &&
                selectTargetsReq.targetsList.flatMap { t -> t.targetsList.map { it.targetInstanceId } }.containsAll(listOf(first, second))
        )

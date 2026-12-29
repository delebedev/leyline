package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.copilot.consult
import leyline.game.data.CardRepository
import leyline.game.data.ForgeCardRepository
import leyline.game.data.ModalAbilityInfo
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.IdType
import wotc.mtgo.gre.external.messaging.Messages.NumericInputType
import wotc.mtgo.gre.external.messaging.Messages.SelectNReq

/**
 * A mode or effect choice the card catalog lists no modes for is asked by label, and names what
 * asks it: an ability on the stack, a trigger being put there, or only a card.
 */
class LabelledModeChoiceTest :
    SessionTest({
        fun board(
            field: String,
            hand: String = "",
            graveyard: String = "",
            opposing: String = "Wall of Stone",
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=$hand
            humanbattlefield=$field
            humangraveyard=$graveyard
            humanlibrary=Swamp;Swamp;Swamp;Swamp
            aibattlefield=$opposing
            ailibrary=Swamp;Swamp
            """.trimIndent()

        val desecratorBoard =
            board("Swamp;Swamp;Swamp;Swamp;Swamp;Swamp", "Cemetery Desecrator", "Grizzly Bears;Swamp", opposing = "Raging Goblin")

        fun labelled(
            name: String,
            puzzle: String,
            block: suspend MatchFlowHarness.() -> Unit,
        ) = session(name, puzzle = puzzle, fullControl = true, cardRepository = ::CatalogWithoutModes, block = block)

        fun MatchFlowHarness.states(from: Int = 0): List<GameStateMessage> =
            allMessages.drop(from).filter { it.hasGameStateMessage() }.map { it.gameStateMessage }

        fun MatchFlowHarness.labelRequest(): SelectNReq = allMessages.last { it.asksByLabel() }.selectNReq

        fun MatchFlowHarness.passUntilLabelRequest(from: Int = 0) =
            passUntil(maxPasses = 8) { allMessages.drop(from).any { it.asksByLabel() } }

        fun SelectNReq.labels(): List<String> = prompt.parametersList.map { it.stringValue }

        /** The latest request names a trigger already shown on top of the stack; returns its instance. */
        fun MatchFlowHarness.shownTrigger(): Int {
            val trigger = labelRequest().sourceId
            val shown = states()
            assertSoftly {
                shown
                    .flatMap { it.gameObjectsList }
                    .last { it.instanceId == trigger }
                    .let { it.type to it.zoneId } shouldBe (GameObjectType.Ability to ZoneIds.STACK)
                // protocol: IdentityAndZones.stack-top-first
                shown
                    .flatMap { it.zonesList }
                    .last { it.zoneId == ZoneIds.STACK }
                    .objectInstanceIdsList
                    .first() shouldBe trigger
            }
            return trigger
        }

        /** The trigger stays the one instance announced, and stays listed, until it resolves. */
        fun MatchFlowHarness.assertOneInstance(
            from: Int,
            trigger: Int,
        ) {
            val until =
                states(from).takeWhile { state ->
                    state.annotationsList.none { AnnotationType.ResolutionStart in it.typeList && it.affectorId == trigger }
                }
            assertSoftly {
                until.flatMap { it.diffDeletedInstanceIdsList }.filter { it == trigger }.shouldBeEmpty()
                until
                    .flatMap { it.zonesList }
                    .filter { it.zoneId == ZoneIds.STACK && trigger !in it.objectInstanceIdsList }
                    .shouldBeEmpty()
                states()
                    .flatMap { it.annotationsList }
                    .filter { AnnotationType.AbilityInstanceCreated in it.typeList }
                    .flatMap { it.affectedIdsList }
                    .filter { it == trigger } shouldHaveSize 1
            }
        }

        fun MatchFlowHarness.enterDesecrator() {
            castSpellByName("Cemetery Desecrator")
            passUntil(maxPasses = 6) { allMessages.last().hasSelectNReq() }
            respondToSelectN(listOf(human.graveyard.iid("Grizzly Bears")))
            passUntilLabelRequest()
        }

        /** Chooses the option whose label contains [label] and resolves the trigger that asked. */
        fun MatchFlowHarness.choosePlacedMode(label: String) {
            val request = labelRequest()
            val trigger = shownTrigger()
            val from = allMessages.size
            respondToSelectN(listOf(request.labels().indexOfFirst { label in it } + 1))
            passUntil(maxPasses = 8) { game().stack.isEmpty }
            assertOneInstance(from, trigger)
        }

        labelled("a trigger placed when another resolves asks its modes, then its target", desecratorBoard) {
            enterDesecrator()
            val request = labelRequest()
            val trigger = shownTrigger()
            val from = allMessages.size
            respondToSelectN(listOf(2))
            val target = allMessages.last { it.hasSelectTargetsReq() }.selectTargetsReq
            selectTargets(listOf(ai.battlefield.iid("Raging Goblin")))
            passUntil(maxPasses = 8) { game().stack.isEmpty }

            assertSoftly {
                request.idsList shouldContainExactly listOf(1, 2)
                request.minSel shouldBe 1
                request.maxSel shouldBe 1
                target.sourceId shouldBe trigger
                assertOneInstance(from, trigger)
                "Raging Goblin" should beInGraveyardOf(ai)
            }
        }

        labelled("a sacrifice paid on attack asks two of three modes", board("Caesar, Legion's Emperor;Grizzly Bears")) {
            passUntil { allMessages.last().hasDeclareAttackersReq() }
            declareAttackers(listOf(human.battlefield.iid("Caesar, Legion's Emperor")))
            passUntil(maxPasses = 4) { allMessages.last().type == GREMessageType.OptionalActionMessage_695e }
            respondToOptionalAction(true)
            respondToEffectCost(listOf(human.battlefield.iid("Grizzly Bears")))
            passUntilLabelRequest()
            val request = labelRequest()
            val trigger = shownTrigger()
            val from = allMessages.size
            respondToSelectN(listOf(1, 2))
            passUntil(maxPasses = 8) { game().stack.isEmpty }

            assertSoftly {
                request.idsList shouldHaveSize 3
                request.minSel shouldBe 2
                request.maxSel shouldBe 2
                assertOneInstance(from, trigger)
                human.life shouldBe 19
                human.getZone(ZoneType.Battlefield).cards.filter { it.isToken } shouldHaveSize 2
            }
        }

        labelled("a sacrifice paid on combat damage asks its modes", board("Gorbag of Minas Morgul", opposing = "Swamp")) {
            passUntil { allMessages.last().hasDeclareAttackersReq() }
            declareAttackers(listOf(human.battlefield.iid("Gorbag of Minas Morgul")))
            passUntil(maxPasses = 8) { allMessages.last().type == GREMessageType.OptionalActionMessage_695e }
            respondToOptionalAction(true)
            respondToEffectCost(listOf(human.battlefield.iid("Gorbag of Minas Morgul")))
            passUntilLabelRequest()
            choosePlacedMode("Draw a card")

            human.getZone(ZoneType.Hand).cards shouldHaveSize 1
        }

        labelled("a removed counter asks the modes of the ability it triggers", board("Guile, Sonic Soldier|Counters:CHARGE=1")) {
            passUntil { allMessages.last().hasDeclareAttackersReq() }
            declareAttackers(listOf(human.battlefield.iid("Guile, Sonic Soldier")))
            passUntilLabelRequest()
            val from = allMessages.size
            respondToSelectN(listOf(2))
            passUntilLabelRequest(from)
            choosePlacedMode("Flash Kick")

            human.battlefield.card("Guile, Sonic Soldier").hasKeyword("Lifelink") shouldBe true
        }

        labelled(
            "energy paid at combat asks the modes of the ability it triggers",
            board("Plains;Plains;Plains;Plains;Plains", "Voltstorm Angel"),
        ) {
            castSpellByName("Voltstorm Angel")
            passUntil(maxPasses = 10) { allMessages.last().type == GREMessageType.OptionalActionMessage_695e }
            respondToOptionalAction(true)
            passUntilLabelRequest()
            choosePlacedMode("vigilance")

            human.battlefield.card("Voltstorm Angel").hasKeyword("Lifelink") shouldBe true
        }

        labelled("mana paid for a tapped creature asks its modes", board("Hylda of the Icy Crown;Swamp;Swamp;Icy Manipulator")) {
            activateAbility("Icy Manipulator")
            selectTargets(listOf(ai.battlefield.iid("Wall of Stone")))
            passUntil(maxPasses = 6) { hasOptionalPayment() }
            respondToOptionalPayment(pay = true)
            passUntilLabelRequest()
            choosePlacedMode("Create a 4/4")

            human.getZone(ZoneType.Battlefield).cards.filter { it.isToken } shouldHaveSize 1
        }

        labelled("mana paid on attack asks up to that many modes", board("Hawkeye, Master Marksman;Swamp;Swamp", opposing = "Swamp")) {
            nextNumericInput(2)
            passUntil { allMessages.last().hasDeclareAttackersReq() }
            declareAttackers(listOf(human.battlefield.iid("Hawkeye, Master Marksman")))
            passUntil(maxPasses = 4) { allMessages.last().type == GREMessageType.OptionalActionMessage_695e }
            respondToOptionalAction(true)
            passUntilLabelRequest()
            val request = labelRequest()
            val trigger = shownTrigger()
            val from = allMessages.size
            respondToSelectN(emptyList())

            assertSoftly {
                request.minSel shouldBe 0
                request.maxSel shouldBe 2
                states(from).flatMap { it.diffDeletedInstanceIdsList }.filter { it == trigger } shouldHaveSize 1
                states(from)
                    .flatMap { it.zonesList }
                    .last { it.zoneId == ZoneIds.STACK }
                    .objectInstanceIdsList
                    .shouldBeEmpty()
                game().stack.isEmpty shouldBe true
            }
        }

        labelled(
            "mana paid on entering asks up to that many modes",
            board("Forest;Forest;Forest;Forest;Forest;Forest", "Tranquil Frillback"),
        ) {
            holdNextNumericInput()
            castSpellByName("Tranquil Frillback")
            passUntil(maxPasses = 4) { allMessages.last().type == GREMessageType.OptionalActionMessage_695e }
            respondToOptionalAction(true)
            consult("live", allMessages.last { it.hasNumericInputReq() }).numericValue shouldBe 3
            respondToNumericInput(1)
            passUntilLabelRequest()
            choosePlacedMode("gain 4 life")

            val count = allMessages.single { it.hasNumericInputReq() }
            assertSoftly {
                count.numericInputReq.numericInputType shouldBe NumericInputType.ChooseAnyAmount
                count.prompt.parametersList
                    .single { it.parameterName == "instruction" }
                    .stringValue shouldBe "How many times do you want to pay {G} for Tranquil Frillback?"
                human.life shouldBe 24
            }
        }

        labelled("an activated ability that asks while it resolves is named by its stack instance", board("Transmutation Font")) {
            activateAbility("Transmutation Font")
            val ability = states().flatMap { it.gameObjectsList }.last { it.type == GameObjectType.Ability }
            passUntilLabelRequest()

            labelRequest().sourceId shouldBe ability.instanceId
        }

        labelled(
            "a triggered ability that asks while it resolves is named by its stack instance",
            board("Tireless Provisioner", "Forest"),
        ) {
            playLand()
            val ability = states().flatMap { it.gameObjectsList }.last { it.type == GameObjectType.Ability }
            passUntilLabelRequest()

            labelRequest().sourceId shouldBe ability.instanceId
        }

        labelled("a spell that asks while it resolves is named by its card", board("Forest", "Abundant Harvest")) {
            castSpellByName("Abundant Harvest")
            val spell = states().flatMap { it.gameObjectsList }.last { it.type == GameObjectType.Card && it.zoneId == ZoneIds.STACK }
            passUntilLabelRequest()

            labelRequest().sourceId shouldBe spell.instanceId
        }

        labelled("an ability that asks before it is activated is named by its card", board("Goblin Cratermaker;Mountain;Mountain")) {
            activateAbility("Goblin Cratermaker")

            labelRequest().sourceId shouldBe human.battlefield.iid("Goblin Cratermaker")
        }
    })

/** The card catalog without a mode list for any card. */
private class CatalogWithoutModes(
    private val catalog: CardRepository = ForgeCardRepository.open(),
) : CardRepository by catalog {
    override fun lookupModalOptions(cardGrpId: Int): ModalAbilityInfo? = null
}

private fun GREToClientMessage.asksByLabel(): Boolean = hasSelectNReq() && selectNReq.idType == IdType.PromptParameterIndex

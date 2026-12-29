package leyline.session.formats

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.assertAccumulatorConsistent
import leyline.testkit.detail
import leyline.testkit.findZoneTransfer
import leyline.testkit.lastGsmMatching
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CardMechanicType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType

private val COMMANDER_RETURN_UNSUMMON_PUZZLE =
    """
    [metadata]
    Name:Commander Return Unsummon
    Goal:Move a commander toward its owner's hand and choose whether to return it to command.
    Turns:3
    Difficulty:Tutorial
    Description:Arabella starts on the battlefield as the human commander with Unsummon ready.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=25
    AILife=25

    humanhand=Unsummon
    humanbattlefield=Arabella, Abandoned Doll|IsCommander;Island;Island
    humanlibrary=Island;Island;Island;Island;Island
    aibattlefield=Mountain;Mountain
    ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
    """.trimIndent()

private val COMMANDER_RETURN_SWORDS_PUZZLE =
    """
    [metadata]
    Name:Commander Return Swords
    Goal:Exile a commander, then return it to command through the state-based choice.
    Turns:3
    Difficulty:Tutorial
    Description:Arabella starts on the battlefield as the human commander with Swords to Plowshares ready.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=25
    AILife=25

    humanhand=Swords to Plowshares
    humanbattlefield=Arabella, Abandoned Doll|IsCommander;Plains;Plains
    humanlibrary=Plains;Plains;Plains;Plains;Plains
    aibattlefield=Mountain;Mountain
    ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
    """.trimIndent()

private val COMMANDER_TOP_OR_BOTTOM_PUZZLE =
    """
    [metadata]
    Name:Commander Top Or Bottom
    Goal:Put a commander on the top or bottom of its owner's library.
    Turns:3
    Difficulty:Tutorial
    Description:Arabella starts on the battlefield as the human commander with Plan for All Outcomes ready.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=25
    AILife=25

    humanhand=Plan for All Outcomes
    humanbattlefield=Arabella, Abandoned Doll|IsCommander;Island;Island;Island;Island
    humanlibrary=Island;Island;Island;Island;Island
    ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
    """.trimIndent()

class BrawlCommanderPromptSessionTest :
    SessionTest({
        session(
            "a commander that dies is offered the command zone under its graveyard instance and moves from there",
            puzzleFile = "data/puzzles/commander-return-self-bolt.pzl",
        ) {
            val commanderName = "Arabella, Abandoned Doll"
            val oldIid = instanceIdOf(commanderName, zone = ZoneType.Battlefield)

            castSpellByName("Lightning Bolt").shouldBeTrue()
            val beforeResolve = messageSnapshot()
            selectTargets(listOf(oldIid))
            passPriority()

            val promptMessages = messagesSince(beforeResolve)
            val optionalGre = promptMessages.firstOrNull { it.type == GREMessageType.OptionalActionMessage_695e }
            optionalGre.shouldNotBeNull()
            val optional = optionalGre.optionalActionMessage
            val recipientId = optional.recipientIdsList.single()
            val transfer = promptMessages.lastGsmMatching { it.findZoneTransfer(recipientId) != null }?.findZoneTransfer(recipientId)
            transfer.shouldNotBeNull()

            // protocol: OptionalActionMessage.commander-recipient, OptionalActionMessage.commander-parameters
            // protocol: OptionalActionMessage.commander-accept
            assertSoftly {
                optionalGre.prompt.promptId shouldBe PromptIds.COMMANDER_RETURN_TO_COMMAND
                optional.optionalActionTypesList shouldContain CardMechanicType.ZoneTransfer_a57f
                optional.recipientIdsList shouldHaveSize 1
                // The prompt names the card the death moved to the graveyard.
                optional.sourceId shouldBe recipientId
                accumulator.objects.getValue(recipientId).zoneId shouldBe ZoneIds.P1_GRAVEYARD
                optionalGre.prompt.parametersList.map { it.numberValue } shouldBe listOf(0, recipientId)
                transfer.category shouldBe "SBA_Damage"
                transfer.zoneSrc shouldBe ZoneIds.BATTLEFIELD
                transfer.zoneDest shouldBe ZoneIds.P1_GRAVEYARD
                human.getZone(ZoneType.Command).cards.count { it.name == commanderName } shouldBe 1
                val commandId =
                    accumulator.objects.values
                        .single { it.zoneId == ZoneIds.COMMAND }
                        .instanceId
                val move = messagesSince(beforeResolve).lastGsmMatching { it.findZoneTransfer(commandId) != null }
                move.shouldNotBeNull()
                val moveTransfer = move.findZoneTransfer(commandId).shouldNotBeNull()
                moveTransfer.zoneSrc shouldBe ZoneIds.P1_GRAVEYARD
                moveTransfer.zoneDest shouldBe ZoneIds.COMMAND
                val rename = move.annotationsList.single { AnnotationType.ObjectIdChanged in it.typeList }
                rename.detail("orig_id")?.getValueInt32(0) shouldBe recipientId
                rename.detail("new_id")?.getValueInt32(0) shouldBe commandId
                assertAccumulatorConsistent("after accepted commander return prompt")
            }
        }

        session(
            "a declined commander return leaves the commander in the graveyard under the instance the prompt named",
            puzzleFile = "data/puzzles/commander-return-self-bolt.pzl",
        ) {
            val commanderName = "Arabella, Abandoned Doll"
            val oldIid = instanceIdOf(commanderName, zone = ZoneType.Battlefield)

            holdNextOptionalAction()
            castSpellByName("Lightning Bolt").shouldBeTrue()
            val beforeResolve = messageSnapshot()
            selectTargets(listOf(oldIid))

            val optionalGre = messagesSince(beforeResolve).firstOrNull { it.type == GREMessageType.OptionalActionMessage_695e }
            optionalGre.shouldNotBeNull()
            val recipientId = optionalGre.optionalActionMessage.recipientIdsList.single()
            respondToOptionalAction(accept = false)

            assertSoftly {
                optionalGre.prompt.promptId shouldBe PromptIds.COMMANDER_RETURN_TO_COMMAND
                human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContain commanderName
                accumulator.objects.getValue(recipientId).zoneId shouldBe ZoneIds.P1_GRAVEYARD
                assertAccumulatorConsistent("after declined commander return prompt")
            }
        }

        session("commander moving to hand keeps the replacement prompt", puzzle = COMMANDER_RETURN_UNSUMMON_PUZZLE) {
            val commanderName = "Arabella, Abandoned Doll"
            val oldIid = instanceIdOf(commanderName, zone = ZoneType.Battlefield)

            holdNextOptionalAction()
            castSpellByName("Unsummon").shouldBeTrue()
            val beforeResolve = messageSnapshot()
            selectTargets(listOf(oldIid))

            val promptMessages = messagesSince(beforeResolve)
            val optionalGre = promptMessages.firstOrNull { it.type == GREMessageType.OptionalActionMessage_695e }
            optionalGre.shouldNotBeNull()
            respondToOptionalAction(accept = false)
            val recipientId = optionalGre.optionalActionMessage.recipientIdsList.single()
            val transfer = promptMessages.lastGsmMatching { it.findZoneTransfer(recipientId) != null }?.findZoneTransfer(recipientId)
            transfer.shouldNotBeNull()

            assertSoftly {
                optionalGre.prompt.promptId shouldBe PromptIds.COMMANDER_RETURN_TO_COMMAND
                transfer.category shouldBe "Bounce"
                transfer.zoneSrc shouldBe ZoneIds.BATTLEFIELD
                transfer.zoneDest shouldBe ZoneIds.P1_HAND
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContain commanderName
                assertAccumulatorConsistent("after declined commander hand replacement")
            }
        }

        session("commander reaching exile uses the state-based return prompt", puzzle = COMMANDER_RETURN_SWORDS_PUZZLE) {
            val commanderName = "Arabella, Abandoned Doll"
            val oldIid = instanceIdOf(commanderName, zone = ZoneType.Battlefield)

            holdNextOptionalAction()
            castSpellByName("Swords to Plowshares").shouldBeTrue()
            val beforeResolve = messageSnapshot()
            selectTargets(listOf(oldIid))

            val promptMessages = messagesSince(beforeResolve)
            val optionalGre = promptMessages.firstOrNull { it.type == GREMessageType.OptionalActionMessage_695e }
            optionalGre.shouldNotBeNull()
            val recipientId = optionalGre.optionalActionMessage.recipientIdsList.single()
            val transfer = promptMessages.lastGsmMatching { it.findZoneTransfer(recipientId) != null }?.findZoneTransfer(recipientId)
            transfer.shouldNotBeNull()
            assertSoftly {
                // The exile is not yet published when the prompt is built: it shows the commander in exile under its own instance.
                optionalGre.optionalActionMessage.sourceId shouldBe recipientId
                accumulator.objects.getValue(recipientId).zoneId shouldBe ZoneIds.EXILE
                optionalGre.prompt.parametersList.map { it.numberValue } shouldBe listOf(0, recipientId)
            }
            respondToOptionalAction(accept = true)

            assertSoftly {
                optionalGre.prompt.promptId shouldBe PromptIds.COMMANDER_RETURN_TO_COMMAND
                transfer.category shouldBe "Exile"
                transfer.zoneDest shouldBe ZoneIds.EXILE
                human.getZone(ZoneType.Command).cards.map { it.name } shouldContain commanderName
                assertAccumulatorConsistent("after accepted commander exile return")
            }
        }

        session(
            "a commander's owner chooses top before the command zone is offered",
            puzzle = COMMANDER_TOP_OR_BOTTOM_PUZZLE,
            fullControl = true,
        ) {
            val commanderName = "Arabella, Abandoned Doll"
            val commander = instanceIdOf(commanderName, zone = ZoneType.Battlefield)

            castSpellByName("Plan for All Outcomes").shouldBeTrue()
            passPriority()
            val beforeChoice = messageSnapshot()
            selectTargets(listOf(commander))
            passPriority()

            val choice = messagesSince(beforeChoice).firstOrNull { it.hasSelectNReq() }
            choice.shouldNotBeNull()
            val labels =
                choice.selectNReq.prompt.parametersList
                    .map { it.stringValue }
            labels shouldBe listOf("Top", "Bottom")
            holdNextOptionalAction()
            respondToSelectN(listOf(choice.selectNReq.idsList[labels.indexOf("Top")]))
            respondToOptionalAction(accept = false)

            human
                .getZone(ZoneType.Library)
                .cards
                .first()
                .name shouldBe commanderName
        }

        session(
            "a commander's owner chooses bottom before the command zone is offered",
            puzzle = COMMANDER_TOP_OR_BOTTOM_PUZZLE,
            fullControl = true,
        ) {
            val commanderName = "Arabella, Abandoned Doll"
            val commander = instanceIdOf(commanderName, zone = ZoneType.Battlefield)

            castSpellByName("Plan for All Outcomes").shouldBeTrue()
            passPriority()
            val beforeChoice = messageSnapshot()
            selectTargets(listOf(commander))
            passPriority()

            val choice = messagesSince(beforeChoice).firstOrNull { it.hasSelectNReq() }
            choice.shouldNotBeNull()
            val labels =
                choice.selectNReq.prompt.parametersList
                    .map { it.stringValue }
            labels shouldBe listOf("Top", "Bottom")
            holdNextOptionalAction()
            respondToSelectN(listOf(choice.selectNReq.idsList[labels.indexOf("Bottom")]))
            respondToOptionalAction(accept = false)

            human
                .getZone(ZoneType.Library)
                .cards
                .last()
                .name shouldBe commanderName
        }
    })

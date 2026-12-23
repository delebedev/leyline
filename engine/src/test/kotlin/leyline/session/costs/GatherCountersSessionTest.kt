package leyline.session.costs

import forge.game.card.Card
import forge.game.card.CounterEnumType
import forge.game.player.Player
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.gameStateMessages
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.EffectCostType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

/** Session proof for costs that remove counters from among permanents. */
class GatherCountersSessionTest :
    SessionTest({
        session(
            "Hopeful Initiate gathers counters across creatures before destroying target",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                removesummoningsickness=true

                humanbattlefield=Hopeful Initiate|Counters:P1P1=1;Hopeful Initiate|Counters:P1P1=1;Plains;Plains;Plains
                humanlibrary=Plains;Plains;Plains
                aibattlefield=Sol Ring
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            turns = 3,
        ) {
            val sources = human.getZone(ZoneType.Battlefield).cards.filter { it.name == "Hopeful Initiate" }
            sources.size shouldBe 2
            val sourceIids = sources.map { human.battlefield.iid(it) }
            val targetIid = ai.battlefield.iid("Sol Ring")
            val before = messageSnapshot()

            activateAbility("Hopeful Initiate") shouldBe true
            passUntil(maxPasses = 20) { messagesSince(before).any { it.hasSelectTargetsReq() } }
                .also { found ->
                    if (!found) error("No SelectTargetsReq; messages=${messagesSince(before).map { it.type }}")
                }
            selectTargets(listOf(targetIid))
            passUntil(maxPasses = 20) { messagesSince(before).any { it.hasPayCostsReq() } }
                .also { found ->
                    if (!found) error("No PayCostsReq; messages=${messagesSince(before).map { it.type }}")
                }

            val prompt = messagesSince(before).last { it.hasPayCostsReq() }
            val payCosts = prompt.payCostsReq
            val gather = payCosts.effectCostReq.gatherReq
            val destination = gather.destinationId
            val cardId =
                prompt.prompt.parametersList
                    .single { it.parameterName == "CardId" }
                    .numberValue
            val stackAbilityIids =
                messagesSince(before)
                    .gameStateMessages()
                    .flatMap { it.gameObjectsList }
                    .filter { it.type == GameObjectType.Ability }
                    .map { it.instanceId }

            // protocol: PayCostsReq.gather-shape, PayCostsReq.effect-prompt, PayCostsReq.effect-cancel
            assertSoftly {
                payCosts.effectCostReq.effectCostType shouldBe EffectCostType.GatherCounters
                payCosts.paymentActions.actionsList shouldBe emptyList()
                payCosts.effectCostReq.gatherReq.sourcesList
                    .map { it.sourceId } shouldContainExactlyInAnyOrder sourceIids
                payCosts.effectCostReq.gatherReq.sourcesList
                    .map { it.maxAmount } shouldBe listOf(1, 1)
                gather.amountToGather shouldBe 2
                cardId shouldBe destination
                stackAbilityIids shouldContain destination
                prompt.prompt.promptId shouldBe PromptIds.GATHER_TWO_P1P1_COUNTERS
                prompt.allowCancel shouldBe wotc.mtgo.gre.external.messaging.Messages.AllowCancel.Abort
                prompt.allowUndo shouldBe true
            }

            respondToGatherCounters(sourceIids.map { it to 1 })
            passUntil(maxPasses = 20) {
                ai.getZone(ZoneType.Graveyard).cards.any { it.name == "Sol Ring" }
            }

            assertSoftly {
                sources.forEach { it.getCounters(forge.game.card.CounterEnumType.P1P1) shouldBe 0 }
                ai.getZone(ZoneType.Battlefield).cards.none { it.name == "Sol Ring" } shouldBe true
                ai.getZone(ZoneType.Graveyard).cards.any { it.name == "Sol Ring" } shouldBe true
                bridge.cutCoordinator.oneShotPayCosts
                    .current() shouldBe null
                allMessages.none { it.hasSelectNReq() && it.selectNReq.idsList.any { id -> id in sourceIids } } shouldBe true
            }
        }

        fun retribution(counters: List<Int>) =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            removesummoningsickness=true

            humanbattlefield=Retribution of the Ancients;${counters.joinToString(";") { "Grizzly Bears|Counters:P1P1=$it" }};Swamp
            humanlibrary=Swamp;Swamp;Swamp
            aibattlefield=Craw Wurm
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        fun MatchFlowHarness.bears() = human.getZone(ZoneType.Battlefield).cards.filter { it.name == "Grizzly Bears" }

        fun Player.onBattlefield(name: String) = getZone(ZoneType.Battlefield).cards.any { it.name == name }

        fun Card.p1p1() = getCounters(CounterEnumType.P1P1)

        /** Activates Retribution of the Ancients for [x], targeting Craw Wurm; returns the log position before it. */
        fun MatchFlowHarness.activateRetribution(x: Int): Int {
            val before = messageSnapshot()
            holdNextNumericInput()
            activateAbility("Retribution of the Ancients") shouldBe true
            passUntil(maxPasses = 5) { messagesSince(before).any { it.hasNumericInputReq() } } shouldBe true
            respondToNumericInput(x)
            passUntil(maxPasses = 5) { messagesSince(before).any { it.hasSelectTargetsReq() } } shouldBe true
            selectTargets(listOf(ai.battlefield.iid("Craw Wurm")))
            return before
        }

        session(
            "X counters split over several creatures are paid through one request",
            puzzle = retribution(listOf(3, 2, 1)),
        ) {
            val bears = bears()
            val before = activateRetribution(4)
            val prompt = messagesSince(before).last { it.hasPayCostsReq() }
            val gather = prompt.payCostsReq.effectCostReq.gatherReq
            val iids = bears.map { human.battlefield.iid(it) }

            assertSoftly {
                gather.amountToGather shouldBe 4
                gather.sourcesList.map { it.sourceId to it.maxAmount } shouldContainExactlyInAnyOrder iids.zip(listOf(3, 2, 1))
                prompt.prompt.promptId shouldBe PromptIds.GATHER_P1P1_COUNTERS
                prompt.prompt.parametersList.associate { it.parameterName to it.numberValue } shouldBe
                    mapOf("CardId" to gather.destinationId, "Number" to 4)
            }

            respondToGatherCounters(listOf(iids[0] to 1, iids[1] to 2, iids[2] to 1))
            passUntil(maxPasses = 5) { !ai.onBattlefield("Craw Wurm") } shouldBe true

            assertSoftly {
                bears.map { it.p1p1() } shouldBe listOf(2, 0, 0)
                messagesSince(before).count { it.hasPayCostsReq() } shouldBe 1
                messagesSince(before).none { it.hasSelectNReq() } shouldBe true
            }
        }

        session(
            "X = 0 asks for no counters and still activates",
            puzzle = retribution(listOf(3, 2)),
        ) {
            val before = activateRetribution(0)
            passUntil(maxPasses = 5) { game().stack.isEmpty } shouldBe true

            assertSoftly {
                messagesSince(before).none { it.payCostsReq.hasEffectCostReq() } shouldBe true
                bears().map { it.p1p1() } shouldBe listOf(3, 2)
                human.battlefield.card("Swamp").isTapped shouldBe true
            }
        }

        session(
            "cancelling the counter payment pays nothing and leaves the ability available",
            puzzle = retribution(listOf(3, 2)),
        ) {
            val before = activateRetribution(4)
            messagesSince(before).last().hasPayCostsReq() shouldBe true
            cancelAction()

            assertSoftly {
                bears().map { it.p1p1() } shouldBe listOf(3, 2)
                human.battlefield.card("Swamp").isTapped shouldBe false
                game().stack.isEmpty shouldBe true
            }

            val again = activateRetribution(3)
            respondToGatherCounters(listOf(human.battlefield.iid(bears()[0]) to 3))
            messagesSince(again).count { it.hasPayCostsReq() } shouldBe 1
            bears().map { it.p1p1() } shouldBe listOf(0, 2)
        }

        session(
            "a spell's counter cost names the spell on the stack",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Hierophant Bio-Titan
                humanbattlefield=Grizzly Bears|Counters:P1P1=3;Craw Wurm|Counters:P1P1=2;Forest;Forest;Forest;Forest
                humanlibrary=Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val before = messageSnapshot()
            holdNextNumericInput()
            castSpellByName("Hierophant Bio-Titan") shouldBe true
            passUntil(maxPasses = 5) { messagesSince(before).any { it.hasNumericInputReq() } } shouldBe true
            respondToNumericInput(4)
            val gather =
                messagesSince(before)
                    .last { it.hasPayCostsReq() }
                    .payCostsReq.effectCostReq.gatherReq
            val spell =
                messagesSince(before)
                    .gameStateMessages()
                    .flatMap { it.gameObjectsList }
                    .last { it.instanceId == gather.destinationId }

            assertSoftly {
                gather.amountToGather shouldBe 4
                spell.type shouldBe GameObjectType.Card
                spell.zoneId shouldBe ZoneIds.STACK
            }

            respondToGatherCounters(
                listOf(human.battlefield.iid("Grizzly Bears") to 3, human.battlefield.iid("Craw Wurm") to 1),
            )
            passUntil(maxPasses = 5) { human.onBattlefield("Hierophant Bio-Titan") } shouldBe true
            listOf("Grizzly Bears", "Craw Wurm").map { human.battlefield.card(it).p1p1() } shouldBe listOf(0, 1)
        }

        session(
            "a cost on a non-creature permanent and another counter kind is one request",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                removesummoningsickness=true

                humanbattlefield=The Filigree Sylex|Counters:OIL=6;Sol Ring|Counters:OIL=5,CHARGE=2;Grizzly Bears|Counters:P1P1=3
                humanlibrary=Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val before = messageSnapshot()
            activateAbility("The Filigree Sylex", abilityIndex = 2) shouldBe true
            passUntil(maxPasses = 5) { messagesSince(before).any { it.hasSelectTargetsReq() } } shouldBe true
            selectTargets(listOf(2))
            val prompt = messagesSince(before).last { it.hasPayCostsReq() }
            val gather = prompt.payCostsReq.effectCostReq.gatherReq
            val sylex = human.battlefield.iid("The Filigree Sylex")
            val ring = human.battlefield.iid("Sol Ring")

            assertSoftly {
                prompt.prompt.promptId shouldBe PromptIds.GATHER_COUNTERS
                gather.amountToGather shouldBe 10
                gather.sourcesList.map { it.sourceId to it.maxAmount } shouldContainExactlyInAnyOrder listOf(sylex to 6, ring to 5)
            }
            respondToGatherCounters(listOf(sylex to 5, ring to 5))
            passUntil(maxPasses = 5) { ai.life == 10 } shouldBe true
            assertSoftly {
                human.onBattlefield("The Filigree Sylex") shouldBe false
                human.battlefield.card("Sol Ring").getCounters(CounterEnumType.OIL) shouldBe 0
                human.battlefield.card("Sol Ring").getCounters(CounterEnumType.CHARGE) shouldBe 2
            }
        }

        session(
            "a cost of any counters asks for the kind only on the card holding several",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                removesummoningsickness=true

                humanbattlefield=Tayam, Luminous Enigma;Grizzly Bears|Counters:P1P1=1;Craw Wurm|Counters:P1P1=2,CHARGE=2;Forest;Forest;Forest
                humanlibrary=Forest;Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val before = messageSnapshot()
            activateAbility("Tayam, Luminous Enigma") shouldBe true
            val gather =
                messagesSince(before)
                    .last { it.hasPayCostsReq() }
                    .payCostsReq.effectCostReq.gatherReq
            val bears = human.battlefield.iid("Grizzly Bears")
            val wurm = human.battlefield.iid("Craw Wurm")
            gather.sourcesList.map { it.sourceId to it.maxAmount } shouldContainExactlyInAnyOrder listOf(bears to 1, wurm to 4)

            respondToGatherCounters(listOf(bears to 1, wurm to 2))
            val kinds = messagesSince(before).last { it.hasSelectNReq() }.selectNReq
            kinds.prompt.parametersList.map { it.stringValue } shouldBe listOf("P1P1", "CHARGE")
            // One of each: the second question comes because either kind could still pay.
            respondToSelectN(listOf(2))
            respondToSelectN(listOf(1))
            messagesSince(before).count { msg ->
                msg.selectNReq.prompt.parametersList
                    .any { it.stringValue == "CHARGE" }
            } shouldBe 2
            assertSoftly {
                human.battlefield.card("Grizzly Bears").p1p1() shouldBe 0
                human.battlefield.card("Craw Wurm").p1p1() shouldBe 1
                human.battlefield.card("Craw Wurm").getCounters(CounterEnumType.CHARGE) shouldBe 1
            }
        }

        session(
            "a cost of one or more counters is paid through one request",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Ooze Flux;Grizzly Bears|Counters:P1P1=2;Craw Wurm|Counters:P1P1=2;Forest;Forest
                humanlibrary=Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val before = messageSnapshot()
            holdNextNumericInput()
            activateAbility("Ooze Flux") shouldBe true
            passUntil(maxPasses = 5) { messagesSince(before).any { it.hasNumericInputReq() } } shouldBe true
            respondToNumericInput(3)
            messagesSince(before)
                .last { it.hasPayCostsReq() }
                .payCostsReq.effectCostReq.gatherReq.amountToGather shouldBe 3
            respondToGatherCounters(listOf(human.battlefield.iid("Grizzly Bears") to 1, human.battlefield.iid("Craw Wurm") to 2))
            listOf("Grizzly Bears", "Craw Wurm").map { human.battlefield.card(it).p1p1() } shouldBe listOf(1, 0)
        }

        val overseer =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            removesummoningsickness=true

            humanbattlefield=Overseer of Vault 76|Counters:QUEST=2;Sol Ring|Counters:QUEST=2
            humanlibrary=Forest;Forest;Forest
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        listOf(true, false).forEach { pay ->
            session("a counter paid while a trigger resolves names that trigger, pay=$pay", puzzle = overseer) {
                passUntil(maxPasses = 20) { allMessages.any { it.hasPayCostsReq() } } shouldBe true
                val gather =
                    allMessages
                        .last { it.hasPayCostsReq() }
                        .payCostsReq.effectCostReq.gatherReq
                accumulator.zones.getValue(ZoneIds.STACK).objectInstanceIdsList shouldBe listOf(gather.destinationId)
                accumulator.objects.getValue(gather.destinationId).type shouldBe GameObjectType.Ability

                val quest = { name: String -> human.battlefield.card(name).getCounters(CounterEnumType.QUEST) }
                if (pay) {
                    respondToGatherCounters(
                        listOf(human.battlefield.iid("Overseer of Vault 76") to 1, human.battlefield.iid("Sol Ring") to 2),
                    )
                } else {
                    cancelAction()
                }
                assertSoftly {
                    passUntil(maxPasses = 5) { game().stack.isEmpty } shouldBe true
                    listOf(quest("Overseer of Vault 76"), quest("Sol Ring")) shouldBe if (pay) listOf(1, 0) else listOf(2, 2)
                    human.battlefield.card("Overseer of Vault 76").p1p1() shouldBe if (pay) 1 else 0
                }
            }
        }

        session(
            "a trigger still asks for its counters after its borrowed source died",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                removesummoningsickness=true

                humanhand=Lightning Bolt
                humanbattlefield=Overseer of Vault 76|Owner:AI;Sol Ring|Counters:QUEST=3;Mountain
                humanlibrary=Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            passUntil(maxPasses = 10) { !game().stack.isEmpty } shouldBe true
            castSpellByName("Lightning Bolt") shouldBe true
            selectTargets(listOf(human.battlefield.iid("Overseer of Vault 76")))
            holdNextOptionalAction()
            passUntil(maxPasses = 5) { allMessages.any { it.hasOptionalActionMessage() } } shouldBe true
            respondToOptionalAction(true)
            passUntil(maxPasses = 5) { allMessages.any { it.hasPayCostsReq() } } shouldBe true
            val gather =
                allMessages
                    .last { it.hasPayCostsReq() }
                    .payCostsReq.effectCostReq.gatherReq

            assertSoftly {
                ai.getZone(ZoneType.Graveyard).cards.map { it.name } shouldBe listOf("Overseer of Vault 76")
                accumulator.zones.getValue(ZoneIds.STACK).objectInstanceIdsList shouldBe listOf(gather.destinationId)
            }
            respondToGatherCounters(listOf(human.battlefield.iid("Sol Ring") to 3))
            human.battlefield.card("Sol Ring").getCounters(CounterEnumType.QUEST) shouldBe 0
        }
    })

package leyline.copilot

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ManaRequirement
import wotc.mtgo.gre.external.messaging.Messages.ZoneType as ProtoZoneType

/** What the copilot pays with, or declines to pay, live and on a rebuilt board: Forge AI's answer, or a marked default. */
class PaymentConsultTest :
    SessionTest({
        fun board(
            battlefield: String,
            hand: String = "",
            aiBattlefield: String = "",
            phase: String = "Main1",
            floating: String = "",
        ) = """
            [metadata]
            Name:Payment consult
            Goal:Survive
            Turns:6
            Difficulty:Tutorial
            Description:Answer one payment.
            [state]
            ActivePlayer=Human
            ActivePhase=$phase
            HumanLife=20
            AILife=20
            humanhand=$hand
            humanbattlefield=$battlefield
            humanmanapool=$floating
            humanlibrary=Forest;Forest;Forest;Forest;Forest
            aibattlefield=$aiBattlefield
            ailibrary=Forest;Forest;Forest;Forest;Forest
            """.trimIndent()

        fun MatchFlowHarness.lastPayment(): GREToClientMessage = allMessages.last { it.hasPayCostsReq() }

        /** [prompt] naming what Arena's own requests name: a stack entry, by default the top one. */
        fun MatchFlowHarness.asArena(
            prompt: GREToClientMessage,
            entry: (GameObjectInfo) -> Boolean = { true },
        ): GREToClientMessage {
            val state = state()
            val stack = state.zonesList.single { it.type == ProtoZoneType.Stack }.objectInstanceIdsList
            val named = stack.first { id -> state.gameObjectsList.any { it.instanceId == id && entry(it) } }
            return prompt.toBuilder().apply { payCostsReqBuilder.manaCostBuilderList.forEach { it.objectId = named } }.build()
        }

        fun MatchFlowHarness.reachTax(): GREToClientMessage {
            holdNextOptionalAction()
            passUntil(maxPasses = 40) { hasOptionalPayment() }.shouldBeTrue()
            return lastPayment()
        }

        fun MatchFlowHarness.reachWard(
            spell: String,
            creature: String,
        ): GREToClientMessage {
            castSpellByName(spell).shouldBeTrue()
            holdNextOptionalAction()
            selectTargets(listOf(ai.battlefield.iid(creature)))
            passUntil(maxPasses = 10) { hasOptionalPayment() }.shouldBeTrue()
            return lastPayment()
        }

        fun MatchFlowHarness.treasures() = ai.getZone(ZoneType.Battlefield).cards.count { it.type.hasSubtype("Treasure") }

        for (source in listOf("live", "snapshot")) {
            for (tax in listOf(
                Tax("pays a tax that costs it no spell", "Forest;Forest;Forest;Forest", "", true),
                Tax("keeps its mana for a spell in hand", "Forest;Forest", "Grizzly Bears", false),
                Tax("declines a tax it cannot pay", "Forest", "", false),
            )) {
                session(
                    "The $source consult ${tax.label}",
                    puzzle = board(tax.battlefield, tax.hand, aiBattlefield = "Smothering Tithe"),
                    fullControl = true,
                ) {
                    val request = reachTax()
                    val proposal = consult(source, request)
                    if (source == "snapshot") consult(source, asArena(request)).intent shouldBe proposal.intent
                    assertSoftly(proposal) {
                        (intent != "cancel") shouldBe tax.pays
                        intent shouldBeIn listOf("auto_tap", "pass", "cancel")
                        reason.shouldBeNull()
                    }
                    deliver(proposal)
                    advanceToMain1()
                    treasures() shouldBe if (tax.pays) 0 else 1
                }
            }

            for (ward in listOf(
                WardTax("pays ward for its spell", "Lightning Bolt", "Mountain;Forest;Forest", "", "auto_tap"),
                WardTax("declines ward for a spell that cannot be countered", "Rending Volley", "Mountain;Forest;Forest", "", "cancel"),
                WardTax("pays ward that floating mana covers", "Lightning Bolt", "Mountain", "G G", "pass"),
                WardTax("declines ward that floating mana covers in part", "Lightning Bolt", "Mountain", "G", "cancel"),
                WardTax(
                    "pays ward another card gives",
                    "Lightning Bolt",
                    "Mountain;Forest",
                    "",
                    "auto_tap",
                    listOf("Isamaru, Hound of Konda", "Flowering of the White Tree"),
                ),
            )) {
                session(
                    "The $source consult ${ward.label}",
                    forgeCatalog = true,
                    puzzle = board(ward.battlefield, ward.spell, ward.warded.joinToString(";"), floating = ward.floating),
                ) {
                    val proposal =
                        reachWard(ward.spell, ward.warded.first()).let { request ->
                            consult(source, if (source == "live") request else asArena(request) { it.type == GameObjectType.Card })
                        }
                    assertSoftly(proposal) {
                        intent shouldBe ward.answer
                        reason.shouldBeNull()
                    }
                }
            }
        }

        for (own in listOf(
            TriggerCost("pays for its own trigger", "Forest;Forest", 1, "pass"),
            TriggerCost("declines its own trigger's cost it cannot pay", "Forest", 1, "cancel"),
            TriggerCost("pays for its own trigger with floating mana", "Ornithopter", 0, "pass", floating = "G G"),
        )) {
            session(
                "A rebuilt board ${own.label}",
                forgeCatalog = true,
                puzzle = board("Leaf-Crowned Visionary;${own.battlefield}", "Llanowar Elves", floating = own.floating),
            ) {
                holdNextOptionalAction()
                castSpellByName("Llanowar Elves").shouldBeTrue()
                passUntil(maxPasses = 5) { allMessages.any { it.hasOptionalActionMessage() } }
                val request = GREToClientMessage.newBuilder().setType(GREMessageType.PayCostsReq_695e).setAllowCancel(AllowCancel.Continue)
                val mana = ManaRequirement.newBuilder().addColor(ManaColor.Green_afc9).setCount(1)
                repeat(own.missing) { request.payCostsReqBuilder.addManaCost(mana) }
                val proposal = consult("snapshot", asArena(request.build()))
                assertSoftly(proposal) {
                    intent shouldBe own.answer
                    reason.shouldBeNull()
                }
            }
        }

        session(
            "A rebuilt board pays to save its spell from a counterspell",
            puzzle = board("Mountain;Island;Island;Island;Island", "Shock;It'll Quench Ya!"),
            fullControl = true,
        ) {
            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(2))
            val shock =
                game()
                    .stack
                    .first()
                    .spellAbility.hostCard
            castSpellByName("It'll Quench Ya!").shouldBeTrue()
            selectTargets(listOf(bridge.instanceId(shock)))
            holdNextOptionalAction()
            passUntil(maxPasses = 5) { hasOptionalPayment() }.shouldBeTrue()
            val proposal = consult("snapshot", asArena(lastPayment()) { it.instanceId == bridge.instanceId(shock) })
            assertSoftly(proposal) {
                intent shouldBe "auto_tap"
                reason.shouldBeNull()
            }
        }

        for (source in listOf("live", "snapshot")) {
            session(
                "The $source consult picks among the cards a trigger may sacrifice",
                forgeCatalog = true,
                puzzle = board("Gut, True Soul Zealot;The Master, Multiplied;Serra Angel;Hill Giant;T:w_0_1_goat"),
            ) {
                advanceToCombat()
                holdNextOptionalAction()
                declareAttackers(listOf(human.battlefield.iid("Gut, True Soul Zealot")))
                passUntil(maxPasses = 6) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
                respondToOptionalAction(accept = true)
                val chosen = consult(source, lastPayment())
                assertSoftly {
                    chosen.targets.single().instanceId shouldBe human.battlefield.iid("Hill Giant")
                    chosen.reason.shouldBeNull()
                }
            }

            session(
                "The $source consult sacrifices Forge AI's card to an unless cost",
                forgeCatalog = true,
                puzzle = board("Swamp;Swamp;Swamp;Swamp;Serra Angel;Hill Giant", "Demonlord of Ashmouth"),
            ) {
                castSpellByName("Demonlord of Ashmouth").shouldBeTrue()
                passUntil(maxPasses = 5) { allMessages.any { it.hasPayCostsReq() && it.payCostsReq.hasEffectCostReq() } }.shouldBeTrue()
                val prompt = lastPayment()
                val proposal = consult(source, prompt)
                assertSoftly(proposal) {
                    intent shouldBe "pay_cost"
                    targets.single().instanceId shouldBe human.battlefield.iid("Hill Giant")
                    reason.shouldBeNull()
                }
            }

            session(
                "The $source consult pays a cumulative upkeep once for each age counter",
                forgeCatalog = true,
                puzzle = board("Phyrexian Soulgorger|Counters:AGE=1;Ornithopter;Ornithopter;Serra Angel", phase = "Upkeep"),
                fullControl = true,
            ) {
                passUntil(maxPasses = 60) { allMessages.any { it.hasPayCostsReq() && it.payCostsReq.hasEffectCostReq() } }.shouldBeTrue()
                val prompt = lastPayment()
                val proposal = consult(source, prompt)
                assertSoftly {
                    prompt.payCostsReq.effectCostReq.costSelection.minSel shouldBe 2
                    proposal.intent shouldBe "pay_cost"
                    proposal.targets.size shouldBe 2
                    proposal.reason.shouldBeNull()
                }
            }

            session(
                "The $source consult declines an unless cost Forge AI would not pay",
                forgeCatalog = true,
                puzzle = board("Forest;Forest;Forest;Forest;Forest", "Argothian Wurm"),
            ) {
                castSpellByName("Argothian Wurm").shouldBeTrue()
                passUntil(maxPasses = 5) { allMessages.any { it.hasPayCostsReq() && it.payCostsReq.hasEffectCostReq() } }.shouldBeTrue()
                val proposal = consult(source, lastPayment())
                assertSoftly(proposal) {
                    intent shouldBe "cancel"
                    reason.shouldBeNull()
                }
                deliver(proposal)
                passUntilResolved()
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .groupingBy { it.name }
                    .eachCount() shouldBe
                    mapOf("Forest" to 5, "Argothian Wurm" to 1)
            }

            session(
                "The $source consult pays for an ability activated above a trigger of its own card",
                forgeCatalog = true,
                puzzle = board("Swamp;Swamp;Swamp;Ornithopter;Serra Angel", "Woe Strider"),
                fullControl = true,
            ) {
                castSpellByName("Woe Strider").shouldBeTrue()
                passUntil(maxPasses = 5) { game().stack.firstOrNull()?.isTrigger == true }
                activateAbility("Woe Strider").shouldBeTrue()
                val chosen = consult(source, lastPayment())
                assertSoftly {
                    chosen.intent shouldBe "pay_cost"
                    chosen.targets.single().instanceId shouldBe human.battlefield.iid("Ornithopter")
                    chosen.reason.shouldBeNull()
                }
            }

            session(
                "The $source consult does not pay another card's trigger for an activated ability",
                forgeCatalog = true,
                puzzle = board("Gut, True Soul Zealot;Viscera Seer;Serra Angel;T:c_a_treasure_sac"),
                fullControl = true,
            ) {
                advanceToCombat()
                declareAttackers(listOf(human.battlefield.iid("Gut, True Soul Zealot")))
                passUntil(maxPasses = 3) { game().stack.firstOrNull()?.isTrigger == true }.shouldBeTrue()
                activateAbility("Viscera Seer").shouldBeTrue()
                val prompt = lastPayment()
                val treasure = human.battlefield.iid("Treasure Token")
                val chosen = consult(source, prompt)
                assertSoftly {
                    // Gut's cost would take the Treasure, which Viscera Seer's does not offer.
                    prompt.payCostsReq.effectCostReq.costSelection.idsList shouldNotContain treasure
                    chosen.targets.single().instanceId shouldBe human.battlefield.iid("Viscera Seer")
                    chosen.reason.shouldBeNull()
                }
            }

            session(
                "The $source consult names Forge AI's card for a resolving trigger's sacrifice",
                puzzle = board("Gut, True Soul Zealot;Ornithopter;Hill Giant;Serra Angel"),
            ) {
                advanceToCombat()
                holdNextOptionalAction()
                declareAttackers(listOf(human.battlefield.iid("Gut, True Soul Zealot")))
                passUntil(maxPasses = 6) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
                respondToOptionalAction(accept = true)
                val prompt = lastPayment()
                val selection = prompt.payCostsReq.effectCostReq.costSelection
                val chosen = consult(source, prompt)
                assertSoftly {
                    selection.idsCount shouldBe 3
                    chosen.intent shouldBe "pay_cost"
                    chosen.targets.single().instanceId shouldBe human.battlefield.iid("Ornithopter")
                    chosen.reason.shouldBeNull()
                }

                // Forge AI's card is not among those offered: the first offered card, marked.
                val others = selection.idsList - human.battlefield.iid("Ornithopter")
                val narrowed = prompt.toBuilder()
                narrowed.payCostsReqBuilder.effectCostReqBuilder.costSelectionBuilder
                    .clearIds()
                    .addAllIds(others)
                    .clearWeights()
                    .addAllWeights(others.map { 1 })
                val defaulted = consult(source, narrowed.build())
                assertSoftly {
                    defaulted.targets.single().instanceId shouldBe others.first()
                    defaulted.reason.shouldNotBeNull()
                }
            }

            for (cast in listOf(
                PermanentCast("Kappa Cannoneer", "Island;Island;Ornithopter;Ornithopter;Ornithopter;Ornithopter;Ornithopter"),
                PermanentCast("Venerated Loxodon", "Plains;Plains;Savannah Lions;Savannah Lions;Savannah Lions;Savannah Lions"),
                PermanentCast("Venerated Loxodon", "Plains;Plains;Savannah Lions;Savannah Lions;Savannah Lions;Savannah Lions", "Main1"),
                PermanentCast("Conclave Tribunal", "Plains;Avacyn's Pilgrim;Savannah Lions;Savannah Lions"),
                PermanentCast("Divination", "Inspiring Statuary;Ornithopter;Island"),
                PermanentCast("Sprout Swarm", "Avacyn's Pilgrim;Grizzly Bears"),
            )) {
                session(
                    "The $source consult casts ${cast.spell} in ${cast.phase} with the permanents it needs",
                    forgeCatalog = true,
                    puzzle = board(cast.battlefield, cast.spell, phase = cast.phase),
                    fullControl = true,
                ) {
                    castSpellByName(cast.spell).shouldBeTrue()
                    // Sprout Swarm without its buyback.
                    if (allMessages.any { it.hasCastingTimeOptionsReq() }) respondToOptionalCost(0)
                    val intents = mutableListOf<String>()
                    while (bridge.cutCoordinator.manaSourcePayments.current() != null && intents.size < 10) {
                        val prompt = lastPayment()
                        val proposal = consult(source, prompt)
                        intents += proposal.intent
                        if (proposal.intent == "cancel") break
                        proposal.card?.let { card ->
                            prompt.payCostsReq.paymentActions.actionsList
                                .filter { it.actionType == ActionType.MakePayment }
                                .map { it.instanceId } shouldContain card.instanceId
                        }
                        deliver(proposal)
                    }
                    assertSoftly {
                        intents.dropLast(1).toSet() shouldBe setOf("perform")
                        intents.last() shouldNotBe "cancel"
                        human.getZone(ZoneType.Hand).cards.map { it.name } shouldNotContain cast.spell
                    }
                    if (cast.spell == "Venerated Loxodon") {
                        val lions = human.getZone(ZoneType.Battlefield).cards.filter { it.name == "Savannah Lions" }
                        val tapped = lions.filter { it.isTapped }
                        passUntil(maxPasses = 5) { lions.any { it.netPower == 3 } }
                        assertSoftly {
                            tapped.size shouldBe 3
                            lions.filter { it.netPower == 3 } shouldBe tapped
                        }
                    }
                }
            }

            session(
                "The $source consult leaves Venerated Loxodon to the lands that can pay for it",
                puzzle =
                    board(
                        List(5) { "Plains" }.joinToString(";") + ";Savannah Lions;Savannah Lions",
                        "Venerated Loxodon",
                        phase = "Main2",
                    ),
                fullControl = true,
            ) {
                castSpellByName("Venerated Loxodon").shouldBeTrue()
                val proposal = consult(source, lastPayment())
                deliver(proposal)
                val tapped =
                    human
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .filter { it.isTapped }
                        .map { it.name }
                passUntilResolved()
                assertSoftly {
                    proposal.intent shouldBe "auto_tap"
                    tapped shouldBe List(5) { "Plains" }
                    human.getZone(ZoneType.Battlefield).cards.map { it.name } shouldContain "Venerated Loxodon"
                }
            }

            session(
                "The $source consult pays with a Treasure that the request does not offer",
                forgeCatalog = true,
                puzzle = board("Plains;Plains;Plains;Plains;T:c_a_treasure_sac;Savannah Lions", "Venerated Loxodon"),
            ) {
                castSpellByName("Venerated Loxodon").shouldBeTrue()
                consult(source, lastPayment()).intent shouldBe "pass"
            }

            session(
                "The $source consult does not count the mana of a creature already tapped for convoke",
                forgeCatalog = true,
                puzzle = board("Plains;Avacyn's Pilgrim;Savannah Lions;Savannah Lions;Savannah Lions", "Venerated Loxodon"),
            ) {
                castSpellByName("Venerated Loxodon").shouldBeTrue()
                respondToMakePayment(human.battlefield.iid("Avacyn's Pilgrim"))
                val proposal = consult(source, lastPayment())
                assertSoftly {
                    proposal.intent shouldBe "perform"
                    human
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .filter { it.name == "Savannah Lions" }
                        .map { bridge.instanceId(it) } shouldContain proposal.card?.instanceId
                }
            }

            session(
                "The $source consult still knows the creature that paid for generic mana once only a colour is left",
                forgeCatalog = true,
                // The third Ornithopter pays nothing, which a rebuilt board cannot see.
                puzzle = board("Avacyn's Pilgrim;Ornithopter;Ornithopter;Ornithopter;Savannah Lions", "Conclave Tribunal", phase = "Main1"),
            ) {
                castSpellByName("Conclave Tribunal").shouldBeTrue()
                respondToMakePayment(human.battlefield.iid("Avacyn's Pilgrim"))
                repeat(2) {
                    val offers =
                        lastPayment()
                            .payCostsReq.paymentActions.actionsList
                            .filter { it.actionType == ActionType.MakePayment }
                    respondToMakePayment(offers.first { it.instanceId != human.battlefield.iid("Savannah Lions") }.instanceId)
                }
                val proposal = consult(source, lastPayment())
                assertSoftly {
                    proposal.intent shouldBe "perform"
                    proposal.card?.instanceId shouldBe human.battlefield.iid("Savannah Lions")
                }
            }

            session(
                "The $source consult still counts a Treasure once artifacts have paid the generic mana",
                forgeCatalog = true,
                puzzle =
                    board("Island;T:c_a_treasure_sac;Ornithopter;Ornithopter;Ornithopter", "Reverse Engineer", phase = "Main2"),
            ) {
                castSpellByName("Reverse Engineer").shouldBeTrue()
                val ornithopters =
                    human
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .filter { it.name == "Ornithopter" }
                        .map(bridge::instanceId)
                ornithopters.forEach { respondToMakePayment(it) }
                deliver(consult(source, lastPayment()))
                human.getZone(ZoneType.Hand).cards.count { it.name == "Reverse Engineer" } shouldBe 0
            }

            session(
                "The $source consult cancels a spell Forge finds no way to pay for",
                puzzle = board("Island;Island;" + List(5) { "Ornithopter" }.joinToString(";"), "Kappa Cannoneer"),
            ) {
                castSpellByName("Kappa Cannoneer").shouldBeTrue()
                val proposal = consult(source, lastPayment())
                deliver(proposal)
                assertSoftly {
                    proposal.intent shouldBe "cancel"
                    human.getZone(ZoneType.Hand).cards.map { it.name } shouldContain "Kappa Cannoneer"
                    human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
                }
            }

            session(
                "The $source consult does not count the mana of an artifact already tapped for improvise",
                forgeCatalog = true,
                puzzle = board("Island;Sol Ring;Ornithopter;Ornithopter;Ornithopter", "Kappa Cannoneer", phase = "Main2"),
            ) {
                castSpellByName("Kappa Cannoneer").shouldBeTrue()
                repeat(4) {
                    val offer =
                        lastPayment()
                            .payCostsReq.paymentActions.actionsList
                            .filter { it.actionType == ActionType.MakePayment }
                            .maxBy { it.instanceId == human.battlefield.iid("Sol Ring") }
                    respondToMakePayment(offer.instanceId)
                }
                consult(source, lastPayment()).intent shouldBe "cancel"
            }
        }

        session(
            "A rebuilt board that does not know what the payment is for declines it, marked",
            puzzle = board("Forest;Forest;Forest;Forest", aiBattlefield = "Smothering Tithe"),
            fullControl = true,
        ) {
            val prompt = reachTax().toBuilder()
            prompt.payCostsReqBuilder.manaCostBuilderList.forEach { it.objectId = 0 }
            val proposal = consult("snapshot", prompt.build())
            assertSoftly(proposal) {
                intent shouldBe "cancel"
                reason.shouldNotBeNull()
            }

            // Floating mana leaves nothing to name, and what is on top of the stack is not known here.
            prompt.payCostsReqBuilder.clearManaCost()
            val state = state().toBuilder()
            val stack = state.zonesBuilderList.single { it.type == ProtoZoneType.Stack }
            val unknown =
                GameObjectInfo
                    .newBuilder()
                    .setInstanceId(9001)
                    .setGrpId(999_999)
                    .setType(GameObjectType.Ability)
            state.addGameObjects(unknown.setZoneId(stack.zoneId).setOwnerSeatId(2).setControllerSeatId(2))
            val below = stack.objectInstanceIdsList.toList()
            stack.clearObjectInstanceIds().addObjectInstanceIds(9001).addAllObjectInstanceIds(below)
            val unnamed = SnapshotConsult.consult(state.build(), prompt.build(), 1, bridge.cardRepository).proposal
            assertSoftly(unnamed) {
                intent shouldBe "cancel"
                reason.shouldNotBeNull()
            }
        }
    })

private data class Tax(
    val label: String,
    val battlefield: String,
    val hand: String,
    val pays: Boolean,
)

private data class WardTax(
    val label: String,
    val spell: String,
    val battlefield: String,
    val floating: String,
    val answer: String,
    val warded: List<String> = listOf("Sovereign Okinec Ahau"),
)

private data class TriggerCost(
    val label: String,
    val battlefield: String,
    val missing: Int,
    val answer: String,
    val floating: String = "",
)

private data class PermanentCast(
    val spell: String,
    val battlefield: String,
    val phase: String = "Main2",
)

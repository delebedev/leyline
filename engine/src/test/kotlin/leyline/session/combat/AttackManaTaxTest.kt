package leyline.session.combat

import forge.game.phase.PhaseType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.copilot.CopilotProposalService
import leyline.game.data.KeywordAbilityIds
import leyline.testkit.SessionTest
import leyline.testkit.battlefield
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate

class AttackManaTaxTest :
    SessionTest({
        for (
        (tax, perAttacker, forests) in
        listOf(
            Triple("Ghostly Prison", 2, 4),
            Triple("Ghostly Prison", 2, 3),
            Triple("Ghostly Prison", 2, 2),
            Triple("Archon of Absolution", 1, 3),
        )
        ) {
            session(
                "$tax quotes both attackers with $forests mana sources, then lets the whole attack pay or return",
                fullControl = true,
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Raging Goblin;Grizzly Bears;${List(forests) { "Forest" }.joinToString(";")}
                    humanlibrary=Forest;Forest;Forest;Forest
                    aibattlefield=$tax
                    ailibrary=Plains;Plains;Plains;Plains
                    """.trimIndent(),
            ) {
                passUntil { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
                val goblin = human.battlefield.iid("Raging Goblin")
                val bears = human.battlefield.iid("Grizzly Bears")
                val total = 2 * perAttacker
                val selected = setOf(goblin, bears)
                val forestCards = human.getZone(ZoneType.Battlefield).cards.filter { it.name == "Forest" }

                // protocol: DeclareAttackersReq.total-mana-cost, DeclareAttackersReq.cost-once
                toggleAttackers(listOf(goblin))
                    .last { it.hasDeclareAttackersReq() }
                    .declareAttackersReq
                    .getManaCost(0)
                    .count shouldBe perAttacker
                val declaration = toggleAttackers(listOf(bears)).last { it.hasDeclareAttackersReq() }.declareAttackersReq
                declaration.getManaCost(0).count shouldBe total
                declaration.getManaCost(0).objectId shouldBe ai.battlefield.iid(tax)
                val submitted = messageSnapshot()
                submitAttackers()
                val payment = messagesSince(submitted).single { it.hasPayCostsReq() }
                assertSoftly {
                    payment.payCostsReq.getManaCost(0).count shouldBe total
                    payment.allowCancel shouldBe AllowCancel.Abort
                    payment.allowUndo shouldBe true
                    forestCards.count { it.isTapped } shouldBe 0
                }

                respondToActivateMana(
                    payment.payCostsReq.paymentActions.actionsList
                        .first { it.actionType == ActionType.ActivateMana },
                )
                forestCards.count { it.isTapped } shouldBe 1
                human.hasTappedLandForManaThisTurn() shouldBe true
                val activated = messageSnapshot()
                cancelAction()
                // protocol: DeclareAttackersReq.cost-declined
                val undone = messagesSince(activated).single { it.hasDeclareAttackersReq() }
                val state = messagesSince(activated).single { it.hasGameStateMessage() && it.gameStateId == undone.gameStateId }
                assertSoftly {
                    state.gameStateMessage.type shouldBe GameStateType.Full
                    state.gameStateMessage.update shouldBe GameStateUpdate.Undo
                    undone.declareAttackersReq.attackersList
                        .filter { it.hasSelectedDamageRecipient() }
                        .map { it.attackerInstanceId }
                        .toSet() shouldBe selected
                    undone.declareAttackersReq.getManaCost(0).count shouldBe total
                    forestCards.count { it.isTapped } shouldBe 0
                    human.manaPool.totalMana() shouldBe 0
                    human.hasTappedLandForManaThisTurn() shouldBe false
                }

                val retry = messageSnapshot()
                submitAttackers()
                messagesSince(retry)
                    .single { it.hasPayCostsReq() }
                    .payCostsReq
                    .getManaCost(0)
                    .count shouldBe total
                if (forests >= total) {
                    if (forests == 4) {
                        respondToAutoTap()
                    } else {
                        repeat(total) {
                            val window = allMessages.last { it.hasPayCostsReq() }.payCostsReq
                            respondToActivateMana(window.paymentActions.actionsList.first { it.actionType == ActionType.ActivateMana })
                        }
                    }
                    assertSoftly {
                        game()
                            .phaseHandler.combat.attackers
                            .map { bridge.instanceId(it) }
                            .toSet() shouldBe selected
                        forestCards.count { it.isTapped } shouldBe total
                        human.hasTappedLandForManaThisTurn() shouldBe true
                    }
                } else {
                    val paymentPrompt = allMessages.last { it.hasPayCostsReq() }
                    val proposal = CopilotProposalService(bridge, SeatId(1)).propose(paymentPrompt)
                    proposal.intent shouldBe "unrealizable"
                    proposal.reason?.contains("No attack payment plan was offered") shouldBe true
                    respondToPaymentDone()
                    assertSoftly {
                        forestCards.count { it.isTapped } shouldBe 0
                        game()
                            .phaseHandler.combat.attackers
                            .shouldBeEmpty()
                        allMessages
                            .last { it.hasDeclareAttackersReq() }
                            .declareAttackersReq.attackersList
                            .filter { it.hasSelectedDamageRecipient() }
                            .map { it.attackerInstanceId }
                            .toSet() shouldBe selected
                    }
                }
            }
        }
        session(
            "a source whose own tap enables a mana trigger is not reversible",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Raging Goblin;Grizzly Bears;Ashaya, Soul of the Wild;Barbflare Gremlin;Forest;Mountain
                humanlibrary=Forest;Forest;Forest
                aibattlefield=Ghostly Prison
                ailibrary=Plains;Plains;Plains
                """.trimIndent(),
        ) {
            passUntil { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
            val attackers = listOf(human.battlefield.iid("Raging Goblin"), human.battlefield.iid("Grizzly Bears"))
            val gremlin = human.battlefield.card("Barbflare Gremlin")
            val gremlinId = human.battlefield.iid("Barbflare Gremlin")
            val forest = human.battlefield.card("Forest")
            val forestId = human.battlefield.iid("Forest")
            val safeSources = setOf(forestId, human.battlefield.iid("Mountain"), human.battlefield.iid("Ashaya, Soul of the Wild"))
            declareAttackers(attackers)
            val payment = allMessages.last { it.hasPayCostsReq() }.payCostsReq
            val gremlinOffer = payment.paymentActions.actionsList.singleOrNull { it.instanceId == gremlinId }
            val forestOffer = payment.paymentActions.actionsList.single { it.instanceId == forestId }
            assertSoftly {
                gremlin.isLand shouldBe true
                payment.getManaCost(0).count shouldBe 4
                gremlinOffer shouldBe null
                payment.paymentActions.actionsList
                    .map { it.instanceId }
                    .toSet() shouldBe safeSources
                payment.autoTapActionsReq.autoTapSolutionsCount shouldBe 0
            }
            respondToActivateMana(forestOffer)
            cancelAction()
            assertSoftly {
                human.life shouldBe 20
                gremlin.isTapped shouldBe false
                forest.isTapped shouldBe false
                human.manaPool.totalMana() shouldBe 0
                human.hasTappedLandForManaThisTurn() shouldBe false
            }
        }
        session(
            "an Enlist selection stays on Forge's mixed-cost path rather than showing a plain mana quote",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Benalish Faithbonder;Centaur Courser;Forest;Forest
                humanlibrary=Forest;Forest;Forest
                aibattlefield=Ghostly Prison
                ailibrary=Plains;Plains;Plains
                """.trimIndent(),
        ) {
            passUntil { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
            val attacker = human.battlefield.iid("Benalish Faithbonder")
            val normal = toggleAttackers(listOf(attacker)).last { it.hasDeclareAttackersReq() }.declareAttackersReq
            normal.getManaCost(0).count shouldBe 2
            val enlist =
                toggleAttackers(listOf(attacker), mapOf(attacker to KeywordAbilityIds.ENLIST))
                    .last { it.hasDeclareAttackersReq() }
                    .declareAttackersReq
            enlist.attackersList.single { it.hasSelectedDamageRecipient() }.alternativeGrpId shouldBe KeywordAbilityIds.ENLIST
            enlist.getManaCost(0).count shouldBe 0
        }
        for (safeSources in listOf(false, true)) {
            val artifacts = if (safeSources) ";Sol Ring;Worn Powerstone" else ""
            val result = if (safeSources) "pays through mana artifacts" else "can leave the unpaid declaration"
            session(
                "Mana Flare's pre-floated mana expires, and the player $result",
                fullControl = true,
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Raging Goblin;Grizzly Bears;Forest;Mountain;Swamp$artifacts
                    humanlibrary=Forest;Forest;Forest;Forest
                    aibattlefield=Ghostly Prison;Mana Flare
                    ailibrary=Plains;Plains;Plains;Plains
                    """.trimIndent(),
            ) {
                assertSoftly {
                    activateMana("Forest") shouldBe true
                    human.manaPool.totalMana() shouldBe 2
                    passUntil { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
                    human.manaPool.totalMana() shouldBe 0
                }
                val attackers = listOf(human.battlefield.iid("Raging Goblin"), human.battlefield.iid("Grizzly Bears"))
                declareAttackers(attackers)
                val payment = allMessages.last { it.hasPayCostsReq() }
                val sources = if (safeSources) listOf("Sol Ring", "Worn Powerstone").map { human.battlefield.iid(it) } else emptyList()
                assertSoftly {
                    payment.payCostsReq.getManaCost(0).count shouldBe 4
                    payment.payCostsReq.paymentActions.actionsList
                        .map { it.instanceId }
                        .toSet() shouldBe sources.toSet()
                    payment.allowCancel shouldBe AllowCancel.Abort
                    if (!safeSources) payment.payCostsReq.hasAutoTapActionsReq() shouldBe false
                }
                cancelAction()
                allMessages
                    .last { it.hasDeclareAttackersReq() }
                    .declareAttackersReq.attackersList
                    .count { it.hasSelectedDamageRecipient() } shouldBe 2
                if (safeSources) {
                    val retry = messageSnapshot()
                    submitAttackers()
                    messagesSince(retry)
                        .single { it.hasPayCostsReq() }
                        .payCostsReq
                        .getManaCost(0)
                        .count shouldBe 4
                    sources.forEach { iid ->
                        val offer =
                            allMessages
                                .last { it.hasPayCostsReq() }
                                .payCostsReq.paymentActions.actionsList
                                .single { it.instanceId == iid }
                        respondToActivateMana(offer)
                    }
                    game()
                        .phaseHandler.combat.attackers
                        .map { bridge.instanceId(it) }
                        .toSet() shouldBe attackers.toSet()
                } else {
                    val deselected = deselectAttackers(attackers).last { it.hasDeclareAttackersReq() }.declareAttackersReq
                    deselected.attackersList.none { it.hasSelectedDamageRecipient() } shouldBe true
                    deselected.getManaCost(0).count shouldBe 0
                    val cleared = messageSnapshot()
                    submitAttackers()
                    assertSoftly {
                        passUntil { game().phaseHandler.phase == PhaseType.MAIN2 } shouldBe true
                        messagesSince(cleared).none { it.hasPayCostsReq() } shouldBe true
                        ai.life shouldBe 20
                    }
                }
                assertSoftly {
                    human.battlefield.card("Mountain").isTapped shouldBe false
                    human.battlefield.card("Swamp").isTapped shouldBe false
                }
            }
        }
        session(
            "pays with pre-floated mana after declining an attack with an irreversible source",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Raging Goblin;Grizzly Bears;Leyline Tyrant;Kami of Whispered Hopes;Forest;Mountain;Plains;Swamp;Forbidden Orchard
                humanlibrary=Forest;Forest;Forest;Forest
                aibattlefield=Ghostly Prison
                ailibrary=Plains;Plains;Plains;Plains
                """.trimIndent(),
        ) {
            assertSoftly {
                activateMana("Mountain") shouldBe true
                human.manaPool.totalMana() shouldBe 1
                passUntil { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
                human.manaPool.totalMana() shouldBe 1
            }
            val attackers = listOf(human.battlefield.iid("Raging Goblin"), human.battlefield.iid("Grizzly Bears"))
            declareAttackers(attackers)
            val payment = allMessages.last { it.hasPayCostsReq() }.payCostsReq
            val orchard = human.battlefield.iid("Forbidden Orchard")
            val kami = human.battlefield.iid("Kami of Whispered Hopes")
            val forest = human.battlefield.iid("Forest")
            assertSoftly {
                payment.getManaCost(0).count shouldBe 3
                payment.paymentActions.actionsList.none { it.instanceId == orchard } shouldBe true
                payment.paymentActions.actionsList.none { it.instanceId == kami } shouldBe true
                payment.autoTapActionsReq.autoTapSolutionsList
                    .flatMap { it.autoTapActionsList }
                    .none { it.instanceId == orchard } shouldBe true
            }
            respondToActivateMana(payment.paymentActions.actionsList.single { it.instanceId == forest })
            human.manaPool.totalMana() shouldBe 2
            cancelAction()
            assertSoftly {
                human.manaPool.totalMana() shouldBe 1
                human.battlefield.card("Forest").isTapped shouldBe false
                human.battlefield.card("Forbidden Orchard").isTapped shouldBe false
                human.battlefield.card("Mountain").isTapped shouldBe true
                human.hasTappedLandForManaThisTurn() shouldBe true
                ai.getZone(ZoneType.Battlefield).cards.any { it.type.hasSubtype("Spirit") } shouldBe false
            }
            val retry = messageSnapshot()
            submitAttackers()
            messagesSince(retry)
                .single { it.hasPayCostsReq() }
                .payCostsReq
                .getManaCost(0)
                .count shouldBe 3
            for (land in listOf("Forest", "Plains", "Swamp")) {
                val iid = human.battlefield.iid(land)
                val offer =
                    allMessages
                        .last { it.hasPayCostsReq() }
                        .payCostsReq.paymentActions.actionsList
                        .single { it.instanceId == iid }
                respondToActivateMana(offer)
            }
            assertSoftly {
                human.manaPool.totalMana() shouldBe 0
                game()
                    .phaseHandler.combat.attackers
                    .map { bridge.instanceId(it) }
                    .toSet() shouldBe attackers.toSet()
                human.battlefield.card("Forbidden Orchard").isTapped shouldBe false
            }
        }
    })

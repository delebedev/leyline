package leyline.behavior.cards

import forge.card.MagicColor
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import leyline.acceptance.AcceptancePaths
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.coord.resolveActionOffer
import leyline.bridge.handoff.ActionResponseKey
import leyline.game.mapping.ActionMapper
import leyline.game.mapping.ZoneIds
import leyline.game.snapshot.GrpIdResolver
import leyline.game.snapshot.GsmSnapshot
import leyline.testkit.*
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import leyline.testkit.allAnnotations
import leyline.testkit.beInHandOf
import leyline.testkit.beOnBattlefieldOf
import leyline.testkit.gsm
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import leyline.testkit.StateMapperShell as StateMapper

/**
 * Treasure token grpId resolution — regression test for NPE crash.
 *
 * Crash: Treasure tokens get grpId=0 → SqliteCardRepository.findByGrpId
 * puts null into ConcurrentHashMap → NPE in ActionMapper's action builders.
 *
 * Fix: ActionMapper uses GrpIdResolver.resolve (token-aware) instead
 * of findGrpIdByName (filters isToken=0). SqliteCardRepository guards
 * against null cache puts.
 *
 * Tests the full flow: cast Innkeeper → ETB Treasure → assert grpId →
 * Treasure mana → cast Lightning Bolt → target opponent → win.
 */
class TreasureTokenTest :
    SessionTest({

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
            TestCardRegistry.ensureCardRegistered("Prosperous Innkeeper")
            TestCardRegistry.ensureCardRegistered("Lightning Bolt")
            TestCardRegistry.ensureCardRegistered("Centaur Courser")
        }

        val puzzleText =
            """
            [metadata]
            Name:Treasure Token ETB
            Goal:Win
            Turns:3
            Difficulty:Easy
            Description:Cast Prosperous Innkeeper to create a Treasure token.

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=3

            humanhand=Prosperous Innkeeper;Lightning Bolt
            humanbattlefield=Forest;Forest
            humanlibrary=Forest;Forest;Forest
            aibattlefield=Centaur Courser
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        for (grantedChoice in 0..1) {
            session(
                "each repeated Treasure grant executes its selected ability $grantedChoice",
                puzzleFile = "data/puzzles/granted-treasure-mana.pzl",
                fullControl = true,
            ) {
                castSpellByName("Strike It Rich").shouldBeTrue()
                passUntil { human.getZone(ZoneType.Battlefield).cards.any { it.name == "Treasure Token" } }.shouldBeTrue()
                val treasure = human.battlefield.card("Treasure Token")
                val projection = ActionMapper.buildProjectionFromSnapshot(1, GsmSnapshot.capture(game(), bridge, "test", 0), bridge)
                val grants =
                    projection.offers.filter {
                        val command = it.command as? leyline.bridge.handoff.PlayerAction.ActivateMana
                        command?.ability?.grantorStatic != null
                    }
                val projected =
                    allMessages
                        .flatMap { it.gameStateMessage.gameObjectsList }
                        .last { it.instanceId == human.battlefield.iid(treasure) }
                assertSoftly {
                    grants.size shouldBe 2
                    grants.map { it.action.abilityGrpId }.distinct().size shouldBe 1
                    grants.first().action.abilityGrpId shouldBeGreaterThan 0
                    grants.map { it.action.uniqueAbilityId }.distinct().size shouldBe 2
                    grants.forEach { offer ->
                        projected.uniqueAbilitiesList
                            .any { it.id == offer.action.uniqueAbilityId && it.grpId == offer.action.abilityGrpId }
                            .shouldBeTrue()
                    }
                    bridge.abilityIdentities.ledger.ambiguousCatalogs() shouldBe emptyMap()
                }
                val selected = grants[grantedChoice].action
                val published =
                    accumulator.actions!!.actionsList.single {
                        it.actionType == ActionType.ActivateMana &&
                            it.instanceId == selected.instanceId &&
                            it.uniqueAbilityId == selected.uniqueAbilityId
                    }
                published shouldBe selected
                val redPayment = published.manaPaymentOptionsList.single { it.manaList.single().color == ManaColor.Red_afc9 }
                val strike =
                    accumulator.actions!!.actionsList.single {
                        it.actionType == ActionType.Cast && it.instanceId == human.hand.iid("Lightning Strike")
                    }
                assertSoftly {
                    redPayment.manaList.single().count shouldBe 2
                    published.manaSelectionsList
                        .single()
                        .optionsList
                        .single { it.selectedColor == ManaColor.Red_afc9 }
                        .manaList
                        .single()
                        .count shouldBe 2
                    strike.autoTapSolution.autoTapActionsList
                        .single()
                        .manaPaymentOption
                        .manaList
                        .single()
                        .count shouldBe 2
                }
                val response = published.toBuilder().clearManaPaymentOptions().addManaPaymentOptions(redPayment)
                val catalog =
                    grants
                        .mapIndexed { index, offer -> index.toLong() to offer }
                        .groupBy { ActionResponseKey.from(it.second.action) }
                resolveActionOffer(catalog, response.build())?.second shouldBe grants[grantedChoice]
                resolveActionOffer(catalog, response.clone().clearUniqueAbilityId().build()) shouldBe null
                submitAction(response.build())
                assertSoftly {
                    human.manaPool.totalMana() shouldBe 2
                    human.manaPool.getAmountOfColor(MagicColor.RED) shouldBe 2
                    human
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .none { it.name == "Treasure Token" }
                        .shouldBeTrue()
                }
                castSpellByName("Lightning Strike").shouldBeTrue()
                selectTargets(listOf(OPPONENT_SEAT))
                passUntil { isGameOver() }.shouldBeTrue()
                human.hasWon().shouldBeTrue()
            }
        }

        // protocol: ManaPaid.single-consumer ManaPaid.source-affector Activate_Mana.bracket
        session(
            "full treasure token flow: cast Innkeeper, ETB treasure, bolt for lethal",
            puzzle = puzzleText,
        ) {
            // --- Preconditions ---
            assertSoftly {
                "Prosperous Innkeeper" should beInHandOf(human)
                "Lightning Bolt" should beInHandOf(human)
                "Forest" should beOnBattlefieldOf(human, count = 2)
                ai.life shouldBe 3
            }

            // --- Cast Prosperous Innkeeper (1G) ---
            castSpellByName("Prosperous Innkeeper").shouldBeTrue()

            // Pass until Treasure Token appears on battlefield (spell + ETB trigger resolve)
            repeat(10) {
                if (human.getZone(ZoneType.Battlefield).cards.any { it.name == "Treasure Token" }) return@repeat
                passPriority()
            }
            human
                .getZone(ZoneType.Battlefield)
                .cards
                .any { it.name == "Treasure Token" }
                .shouldBeTrue()

            // --- Assert: Innkeeper + Treasure on battlefield ---
            val bfNames = human.getZone(ZoneType.Battlefield).cards.map { it.name }
            bfNames shouldContain "Prosperous Innkeeper"
            bfNames shouldContain "Treasure Token"

            val treasure = human.battlefield.card("Treasure Token")
            treasure.isToken.shouldBeTrue()

            // --- Regression: Treasure grpId must resolve to non-zero ---
            val treasureGrpId = GrpIdResolver.resolve(treasure, bridge.cardRepository)
            treasureGrpId shouldBeGreaterThan 0

            // --- Regression: buildFromSnapshot must not crash (was NPE) ---
            val snapTreasure = GsmSnapshot.capture(game(), bridge, "test-treasure", 1)
            val gsm =
                StateMapper
                    .buildFromSnapshot(
                        snapTreasure,
                        1,
                        "test-treasure",
                        bridge,
                        viewingSeatId = 1,
                        effectFacts = bridge.materializeEffectProjectionFacts(),
                        abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
                    ).gsm
            gsm.shouldNotBeNull()
            val treasureObj = gsm.gameObjectsList.firstOrNull { it.grpId == treasureGrpId }
            treasureObj.shouldNotBeNull()

            // --- Regression: buildActions must not crash, Treasure has ActivateMana ---
            val actions = ActionMapper.buildFromSnapshot(1, GsmSnapshot.capture(game(), bridge, "test", 0), bridge)
            val manaActions = actions.actionsList.filter { it.actionType == ActionType.ActivateMana }
            manaActions.size shouldBeGreaterThan 0

            val treasureInstanceId = human.battlefield.iid(treasure)
            val treasureMana = manaActions.firstOrNull { it.instanceId == treasureInstanceId }
            treasureMana.shouldNotBeNull()

            // Lightning Bolt should be castable
            val castActions = actions.actionsList.filter { it.actionType == ActionType.Cast }
            castActions.size shouldBe 1

            val beforeBolt = messageSnapshot()

            // --- Cast Lightning Bolt (Treasure provides R via auto-pay) ---
            castSpellByName("Lightning Bolt").shouldBeTrue()

            // Target opponent (seatId 2)
            selectTargets(listOf(OPPONENT_SEAT))

            // Resolve bolt → lethal
            repeat(10) {
                if (isGameOver()) return@repeat
                passPriority()
            }
            isGameOver().shouldBeTrue()

            val castAnnotations = messagesSince(beforeBolt).allAnnotations()
            val sacrifice =
                castAnnotations.single {
                    AnnotationType.ZoneTransfer_af5a in it.typeList && it.detailString("category") == "Sacrifice"
                }
            val castAction =
                castAnnotations.single {
                    AnnotationType.UserActionTaken in it.typeList && it.detailInt("actionType") == ActionType.Cast.number
                }
            val creation =
                castAnnotations.filter { AnnotationType.AbilityInstanceCreated in it.typeList && it.affectorId == treasureInstanceId }
            val payments = castAnnotations.filter { AnnotationType.ManaPaid in it.typeList }
            val manaActivations =
                castAnnotations.filter {
                    AnnotationType.UserActionTaken in it.typeList && it.detailInt("actionType") == ActionType.ActivateMana.number
                }
            val deletions = castAnnotations.filter { AnnotationType.AbilityInstanceDeleted in it.typeList }
            val tap = castAnnotations.single { AnnotationType.TappedUntappedPermanent in it.typeList }
            assertSoftly {
                sacrifice.detailInt("zone_src") shouldBe ZoneIds.BATTLEFIELD
                payments.map { it.affectorId } shouldBe listOf(treasureInstanceId)
                payments.map { it.affectedIdsList } shouldBe listOf(castAction.affectedIdsList)
                payments.map { it.detailInt("color") } shouldBe listOf(ManaColor.Red_afc9.number)
                creation.size shouldBe 1
                tap.affectedIdsList shouldBe listOf(treasureInstanceId)
                tap.affectorId shouldBe creation.single().affectedIdsList.single()
                manaActivations.map { it.affectedIdsList } shouldBe creation.map { it.affectedIdsList }
                deletions.map { it.affectedIdsList } shouldBe creation.map { it.affectedIdsList }
            }

            val contract = ProtocolContract.load(AcceptancePaths.resolve("conformance/contracts/treasure-token-payment.yaml"))
            contract.verify(allMessages)
            val payment = payments.single()
            val duplicatePayment =
                allMessages.map { message ->
                    if (payment in message.gameStateMessage.annotationsList) {
                        message.toBuilder().setGameStateMessage(message.gameStateMessage.toBuilder().addAnnotations(payment)).build()
                    } else {
                        message
                    }
                }
            val rejected = shouldThrow<AssertionError> { contract.verify(duplicatePayment) }
            rejected.message.orEmpty() shouldContain "exact count for {type=ManaPaid"

            // --- Assert: game over, human wins ---
            assertSoftly {
                isGameOver().shouldBeTrue()
                human.hasWon().shouldBeTrue()
                ai.life shouldBe 0
            }
        }

        for ((source, battlefield, residual) in listOf(
            Triple("Goldspan Treasure", "Goldspan Dragon;T:c_a_treasure_sac", 1),
            Triple("Black Lotus", "Black Lotus", 2),
        )) {
            session(
                "$source spends residual mana on another Bolt without activating again",
                fullControl = true,
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20

                    humanhand=Lightning Bolt;Lightning Bolt
                    humanbattlefield=$battlefield
                    humanlibrary=Mountain;Mountain;Mountain
                    ailibrary=Mountain;Mountain;Mountain
                    """.trimIndent(),
            ) {
                val sourceIid = human.battlefield.iid(if (source == "Goldspan Treasure") "Treasure Token" else source)
                val firstCast = messageSnapshot()
                castSpellByName("Lightning Bolt").shouldBeTrue()
                selectTargets(listOf(OPPONENT_SEAT))
                passUntilResolved()
                val firstPayment = messagesSince(firstCast).annotationsOfType(AnnotationType.ManaPaid).single()
                assertSoftly {
                    firstPayment.affectorId shouldBe sourceIid
                    ai.life shouldBe 17
                    human.manaPool.totalMana() shouldBe residual
                }

                val beforeSecond = messageSnapshot()
                castSpellByName("Lightning Bolt").shouldBeTrue()
                selectTargets(listOf(OPPONENT_SEAT))
                passUntilResolved()
                val messages = messagesSince(beforeSecond)
                assertSoftly {
                    ai.life shouldBe 14
                    human.manaPool.totalMana() shouldBe residual - 1
                    val secondPayment = messages.annotationsOfType(AnnotationType.ManaPaid).single()
                    secondPayment.affectorId shouldBe sourceIid
                    secondPayment.affectedIdsList.size shouldBe 1
                    secondPayment.affectedIdsList shouldNotBe firstPayment.affectedIdsList
                    secondPayment.detailInt("color") shouldBe ManaColor.Red_afc9.number
                    messages.annotationsOfType(AnnotationType.AbilityInstanceCreated) shouldBe emptyList()
                    messages.annotationsOfType(AnnotationType.AbilityInstanceDeleted) shouldBe emptyList()
                    val manaActivations =
                        messages
                            .annotationsOfType(AnnotationType.UserActionTaken)
                            .count { it.detailInt("actionType") == ActionType.ActivateMana.number }
                    manaActivations shouldBe 0
                }
            }
        }

        session(
            "Goldspan Dragon's Treasure spends two units in one activation bracket",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=3

                humanhand=Lightning Strike
                humanbattlefield=Goldspan Dragon;T:c_a_treasure_sac
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val treasureIid = human.battlefield.iid("Treasure Token")
            val beforeCast = messageSnapshot()
            castSpellByName("Lightning Strike").shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))
            passUntilResolved()

            val rows = messagesSince(beforeCast).allAnnotations()
            val payments = rows.filter { AnnotationType.ManaPaid in it.typeList }
            val created = rows.single { AnnotationType.AbilityInstanceCreated in it.typeList && it.affectorId == treasureIid }
            val deleted = rows.single { AnnotationType.AbilityInstanceDeleted in it.typeList && it.affectorId == treasureIid }
            assertSoftly {
                payments.map { it.affectorId } shouldBe listOf(treasureIid, treasureIid)
                payments.map { it.detailInt("color") } shouldBe listOf(ManaColor.Red_afc9.number, ManaColor.Red_afc9.number)
                payments.map { it.detailInt("id") }.distinct().size shouldBe 2
                deleted.affectedIdsList shouldBe created.affectedIdsList
                ai.life shouldBe 0
            }
        }
    })

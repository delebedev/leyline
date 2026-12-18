package leyline.behavior.cards

import forge.game.card.Card
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.handoff.TapPaymentDescriptor
import leyline.bridge.handoff.TapPaymentKind
import leyline.bridge.types.ForgeCardId
import leyline.game.codes.DetailKeys
import leyline.game.data.catalogKeywords
import leyline.game.data.grantedKeywordAbilityGrpId
import leyline.game.mapping.ActionMapper
import leyline.game.snapshot.GsmSnapshot
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.allAnnotations
import leyline.testkit.allGameObjects
import leyline.testkit.allPersistentAnnotations
import leyline.testkit.annotationsOfType
import leyline.testkit.beOnBattlefieldOf
import leyline.testkit.detailInt
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate

/**
 * Integration test for vehicle crew mechanic.
 *
 * Validates: crew activation, cost payment (tap creature), vehicle becomes creature, combat attack.
 * Brute Suit (4/3 Vigilance, Crew 1) crewed by Centaur Courser (3/3) attacks for lethal.
 *
 * AILife set to 10 so Centaur Courser's auto-pass attacks (3 damage each) don't kill
 * before we get to crew. After crewing, Brute Suit (4/3) finishes the job.
 */
class VehicleCrewPuzzleTest :
    SessionTest({

        session(
            "granted crew refreshes its identity through arrival payment and departure",
            fullControl = true,
            puzzle =
                """
                [metadata]
                Name:Granted crew
                Goal:Survive
                Turns:2
                Difficulty:Easy

                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Kotori, Pilot Prodigy;Unsummon
                humanbattlefield=Shorikai, Genesis Engine;Colossal Dreadmaw;Island;Island;Island;Plains
                humanlibrary=Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            assertSoftly {
                val vehicle = human.battlefield.card("Shorikai, Genesis Engine")
                val vehicleData = bridge.cardRepository.findByGrpId(bridge.cardRepository.findGrpIdByName(vehicle.name)!!)
                bridge.abilityRegistryFor(vehicle, vehicleData).shouldNotBeNull()
                castSpellByName("Kotori, Pilot Prodigy").shouldBeTrue()
                passUntil(
                    maxPasses = 4,
                ) { human.getZone(ZoneType.Battlefield).cards.any { it.name == "Kotori, Pilot Prodigy" } }.shouldBeTrue()
                val pilot = human.battlefield.card("Kotori, Pilot Prodigy")
                val helper = human.battlefield.card("Colossal Dreadmaw")
                val projection = ActionMapper.buildProjectionFromSnapshot(1, GsmSnapshot.capture(game(), bridge, "test", 0), bridge)
                val crewOffers =
                    projection.offers.filter {
                        val command = it.command as? PlayerAction.ActivateAbility
                        command?.ability?.isCrew == true
                    }
                crewOffers.size shouldBe 2
                val granted = crewOffers.single { (it.command as PlayerAction.ActivateAbility).ability!!.keyword?.isIntrinsic == false }
                val ability = (granted.command as PlayerAction.ActivateAbility).ability!!
                val expectedIdentity = bridge.cardRepository.grantedKeywordAbilityGrpId(ability).shouldNotBeNull()
                granted.action.abilityGrpId shouldBe expectedIdentity
                val payment = after { submitAction(granted.action) }.expectOnePayCostsReq()
                payment.effectCostReq.costSelection.minSel shouldBe 2
                respondToEffectCost(listOf(human.battlefield.iid(pilot)))
                passUntil(maxPasses = 4) { vehicle.isCreature }.shouldBeTrue()
                assertSoftly {
                    pilot.isTapped.shouldBeTrue()
                    helper.isTapped shouldBe false
                    vehicle.isCreature.shouldBeTrue()
                }
                castSpellByName("Unsummon").shouldBeTrue()
                selectTargets(listOf(human.battlefield.iid(pilot)))
                passUntil(maxPasses = 4) { human.getZone(ZoneType.Hand).cards.any { it.name == "Kotori, Pilot Prodigy" } }.shouldBeTrue()
                val remaining = ActionMapper.buildProjectionFromSnapshot(1, GsmSnapshot.capture(game(), bridge, "test", 0), bridge)
                remaining.offers.any { it.action.abilityGrpId == expectedIdentity } shouldBe false
            }
        }

        session(
            "crew added by a copy effect pays its tap cost",
            fullControl = true,
            puzzle =
                """
                [metadata]
                Name:Copied crew
                Goal:Crew the copy.
                Turns:2
                Difficulty:Easy

                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Imposter Mech
                humanbattlefield=Island;Island;Craw Wurm
                humanlibrary=Island;Island;Island
                aibattlefield=Grizzly Bears
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            castSpellByName("Imposter Mech").shouldBeTrue()
            val copied =
                passUntil(maxPasses = 6) {
                    val prompt = pendingPrompt()
                    when {
                        prompt?.hasOptionalActionMessage() == true -> respondToOptionalAction(accept = true)
                        prompt?.hasSelectNReq() == true -> respondToSelectN(listOf(ai.battlefield.iid("Grizzly Bears")))
                    }
                    human.getZone(ZoneType.Battlefield).cards.count { it.name == "Grizzly Bears" } == 1
                }
            copied.shouldBeTrue()
            val copy = human.battlefield.card("Grizzly Bears")
            val wurm = human.battlefield.card("Craw Wurm")
            val crewOffer =
                ActionMapper
                    .buildProjectionFromSnapshot(1, GsmSnapshot.capture(game(), bridge, "test", 0), bridge)
                    .offers
                    .single { (it.command as? PlayerAction.ActivateAbility)?.ability?.isCrew == true }
            val mechCrewRow =
                bridge.cardRepository
                    .findByGrpId(bridge.cardRepository.findGrpIdByName("Imposter Mech")!!)!!
                    .abilityIds
                    .map { it.first }
                    .single { "crew" in bridge.cardRepository.catalogKeywords(it) }
            crewOffer.action.abilityGrpId shouldBe mechCrewRow
            val payment = after { submitAction(crewOffer.action) }.expectOnePayCostsReq()
            payment.effectCostReq.costSelection.idsList shouldContain human.battlefield.iid(wurm)
            respondToEffectCost(listOf(human.battlefield.iid(wurm)))
            passUntil(maxPasses = 4) { copy.isCreature }.shouldBeTrue()
            assertSoftly {
                isGameOver() shouldBe false
                wurm.isTapped.shouldBeTrue()
                copy.isCreature.shouldBeTrue()
            }
        }

        session(
            "a copy of a vehicle that prints crew offers each crew with an identity and pays it",
            fullControl = true,
            puzzle =
                """
                [metadata]
                Name:Copy of a Vehicle crews
                Goal:Survive
                Turns:2
                Difficulty:Easy

                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Imposter Mech
                humanbattlefield=Karn, the Great Creator|Counters:LOYALTY=5;Island;Island;Craw Wurm
                humanlibrary=Island;Island;Island
                aibattlefield=Cultivator's Caravan
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val caravan = ai.battlefield.card("Cultivator's Caravan")
            val caravanIid = ai.battlefield.iid(caravan)
            activateAbility("Karn, the Great Creator").shouldBeTrue()
            val animated =
                passUntil(maxPasses = 6) {
                    if (pendingPrompt()?.hasSelectTargetsReq() == true) selectTargets(listOf(caravanIid))
                    caravan.isCreature && game().stack.isEmpty
                }
            animated.shouldBeTrue()
            castSpellByName("Imposter Mech").shouldBeTrue()
            val copied =
                passUntil(maxPasses = 6) {
                    val prompt = pendingPrompt()
                    when {
                        prompt?.hasOptionalActionMessage() == true -> respondToOptionalAction(accept = true)
                        prompt?.hasSelectNReq() == true -> respondToSelectN(listOf(caravanIid))
                    }
                    human.getZone(ZoneType.Battlefield).cards.any { it.name == "Cultivator's Caravan" }
                }
            copied.shouldBeTrue()
            val copy = human.battlefield.card("Cultivator's Caravan")
            val wurm = human.battlefield.card("Craw Wurm")
            val crewOffers =
                ActionMapper
                    .buildProjectionFromSnapshot(1, GsmSnapshot.capture(game(), bridge, "test", 0), bridge)
                    .offers
                    .filter { (it.command as? PlayerAction.ActivateAbility)?.ability?.isCrew == true }
            crewOffers.map { it.action.abilityGrpId }.distinct().count { it != 0 } shouldBe 2
            val payment = after { submitAction(crewOffers.last().action) }.expectOnePayCostsReq()
            respondToEffectCost(listOf(human.battlefield.iid(wurm)))
            passUntil(maxPasses = 4) { copy.isCreature }.shouldBeTrue()
            assertSoftly {
                payment.effectCostReq.costSelection.idsList shouldContain human.battlefield.iid(wurm)
                isGameOver() shouldBe false
                wurm.isTapped.shouldBeTrue()
            }
        }

        session(
            "crew copied onto a renamed copy names the copied card's row and pays its tap cost",
            fullControl = true,
            puzzleFile = "data/puzzles/renamed-copy-crew.pzl",
        ) {
            val module = human.battlefield.card("Mole Module")
            val bears = human.battlefield.card("Grizzly Bears")
            activateAbility("Mole Module").shouldBeTrue()
            respondToEffectCost(listOf(human.battlefield.iid("Craw Wurm")))
            passUntil(maxPasses = 4) { module.isCreature }.shouldBeTrue()
            val irma = human.battlefield.card("Irma, Part-Time Mutant")
            val copied =
                passUntil(maxPasses = 8) {
                    if (pendingPrompt()?.hasSelectTargetsReq() == true) selectTargets(listOf(human.battlefield.iid(module)))
                    irma.keywords.any { it.original.startsWith("Crew") } && game().stack.isEmpty
                }
            copied.shouldBeTrue()
            val moduleCrewRow =
                bridge.cardRepository
                    .findByGrpId(bridge.cardRepository.findGrpIdByName("Mole Module")!!)!!
                    .abilityIds
                    .map { it.first }
                    .single { "crew" in bridge.cardRepository.catalogKeywords(it) }
            val crewOffer =
                ActionMapper
                    .buildProjectionFromSnapshot(1, GsmSnapshot.capture(game(), bridge, "test", 0), bridge)
                    .offers
                    .single {
                        val command = it.command as? PlayerAction.ActivateAbility
                        command?.ability?.isCrew == true && command.ability.hostCard.id == irma.id
                    }
            val payment = after { submitAction(crewOffer.action) }.expectOnePayCostsReq()
            payment.effectCostReq.costSelection.idsList shouldContain human.battlefield.iid(bears)
            respondToEffectCost(listOf(human.battlefield.iid(bears)))
            val crewed = after { passUntil(maxPasses = 4) { irma.isCreature }.shouldBeTrue() }
            val irmaIid = human.battlefield.iid(irma)
            assertSoftly {
                isGameOver() shouldBe false
                crewOffer.action.abilityGrpId shouldBe moduleCrewRow
                bears.isTapped.shouldBeTrue()
                crewed.messages
                    .allAnnotations()
                    .single { AnnotationType.ShouldntPlay in it.typeList && irmaIid in it.affectedIdsList }
                    .detailInt(DetailKeys.ABILITY_GRP_ID) shouldBe moduleCrewRow
                crewed.messages
                    .allPersistentAnnotations()
                    .single { AnnotationType.ModifiedType in it.typeList && irmaIid in it.affectedIdsList }
                    .detailInt(DetailKeys.SOURCE_ABILITY_GRPID) shouldBe moduleCrewRow
            }
        }

        session(
            "crew on a vehicle token pays its tap cost",
            fullControl = true,
            puzzle = TOKEN_VEHICLE_PUZZLE,
        ) {
            val vehicle = castSetzerForBlackjack()
            val wurm = human.battlefield.card("Craw Wurm")
            val crewOffer =
                ActionMapper
                    .buildProjectionFromSnapshot(1, GsmSnapshot.capture(game(), bridge, "test", 0), bridge)
                    .offers
                    .single { (it.command as? PlayerAction.ActivateAbility)?.ability?.isCrew == true }
            val payment = after { submitAction(crewOffer.action) }.expectOnePayCostsReq()
            payment.effectCostReq.costSelection.idsList shouldContain human.battlefield.iid(wurm)
            respondToEffectCost(listOf(human.battlefield.iid(wurm)))
            passUntil(maxPasses = 4) { vehicle.isCreature }.shouldBeTrue()
            assertSoftly {
                isGameOver() shouldBe false
                wurm.isTapped.shouldBeTrue()
                vehicle.isCreature.shouldBeTrue()
            }
        }

        session(
            "token source identity lookup leaves the projection unchanged",
            fullControl = true,
            puzzle = TOKEN_VEHICLE_PUZZLE,
        ) {
            val vehicle = castSetzerForBlackjack()
            val vehicleIid = human.battlefield.iid(vehicle)
            val vehicleGrpId = bridge.tokenRegistry.resolve(vehicleIid).shouldNotBeNull()
            bridge.tokenRegistry.retire(vehicleIid)
            val revision = bridge.projectionStateSnapshot().revision
            assertSoftly {
                bridge.cardGrpId(ForgeCardId(vehicle.id)) shouldBe vehicleGrpId
                bridge.projectionStateSnapshot().revision shouldBe revision
                bridge.tokenRegistry.resolve(vehicleIid) shouldBe null
            }
        }

        session(
            "crew vehicle and attack for lethal",
            puzzle =
                """
                [metadata]
                Name:Crew and Attack
                Goal:Win
                Turns:4
                Difficulty:Easy
                Description:Crew Brute Suit with Centaur Courser, then attack for lethal.

                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=10

                humanbattlefield=Brute Suit;Centaur Courser
                humanlibrary=Mountain|Mountain|Mountain|Mountain
                aibattlefield=Coral Merfolk
                ailibrary=Mountain|Mountain|Mountain|Mountain
                """.trimIndent(),
        ) {
            assertSoftly {
                // Runtime priority policy should stop at Main1 when crew ability is available
                phase() shouldBe "MAIN1"

                activateAbility("Brute Suit").shouldBeTrue()
                respondToEffectCost(listOf(human.battlefield.iid("Centaur Courser")))

                // Pass priority until game over — engine runtime handles combat
                passUntil(maxPasses = 40) { isGameOver() }.shouldBeTrue()

                isGameOver().shouldBeTrue()
                human.hasWon().shouldBeTrue()
            }
        }

        session(
            "crew payment binds weighted helpers to the stack ability",
            fullControl = true,
            puzzle =
                """
                [metadata]
                Name:Crew payment prompt
                Goal:Crew Brute Suit.
                Turns:2
                Difficulty:Easy

                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Brute Suit;Wall of Runes;Grizzly Bears
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val wall = human.getZone(ZoneType.Battlefield).cards.single { it.name == "Wall of Runes" }
            wall.addStaticAbility(
                "Mode\$ TapPowerValue | ValidSA\$ Activated.Crew+Vehicle | " +
                    "ValidCard\$ Card.Self | Value\$ Toughness",
            )
            val wallIid = human.battlefield.iid(wall)
            val bearsIid = human.battlefield.iid("Grizzly Bears")
            val vehicleIid = human.battlefield.iid("Brute Suit")
            val paymentSlice = after { activateAbility("Brute Suit").shouldBeTrue() }
            val payment = paymentSlice.expectOnePayCostsReq()
            val paymentMessage = paymentSlice.messages.single { it.hasPayCostsReq() }
            val selection = payment.effectCostReq.costSelection
            val sourceIid =
                paymentMessage.prompt.parametersList
                    .single { it.parameterName == "CardId" }
                    .numberValue
            val sourceObject = paymentSlice.messages.allGameObjects().last { it.instanceId == sourceIid }
            val weightsById = selection.idsList.zip(selection.weightsList).toMap()

            assertSoftly {
                paymentMessage.prompt.promptId shouldBe
                    checkNotNull(TapPaymentDescriptor.grounded(TapPaymentKind.TotalPower, 1)).promptId
                sourceObject.type shouldBe GameObjectType.Ability
                selection.minSel shouldBe 1
                selection.maxSel shouldBe Int.MAX_VALUE
                selection.idsList shouldContain wallIid
                selection.idsList shouldContain bearsIid
                weightsById[wallIid] shouldBe 4
                weightsById[bearsIid] shouldBe 2
            }

            val paymentResult = after { respondToEffectCost(listOf(wallIid)) }
            val tap =
                paymentResult.messages
                    .annotationsOfType(AnnotationType.TappedUntappedPermanent)
                    .single { wallIid in it.affectedIdsList }
            val crewResolution =
                after {
                    passUntil(maxPasses = 4) {
                        human
                            .getZone(ZoneType.Battlefield)
                            .cards
                            .single { it.name == "Brute Suit" }
                            .isCreature
                    }.shouldBeTrue()
                }
            val vehicleUpdate = crewResolution.messages.allGameObjects().lastOrNull { it.instanceId == vehicleIid }
            val vehicleUpdateGsm =
                crewResolution.messages
                    .filter { it.hasGameStateMessage() }
                    .map { it.gameStateMessage }
                    .single { gsm -> gsm.gameObjectsList.any { it.instanceId == vehicleIid } }
            val layerCreated =
                crewResolution.messages
                    .allAnnotations()
                    .singleOrNull { AnnotationType.LayeredEffectCreated in it.typeList }
            val modifiedType =
                crewResolution.messages
                    .allPersistentAnnotations()
                    .singleOrNull { AnnotationType.ModifiedType in it.typeList }

            assertSoftly {
                tap.affectorId shouldBe sourceIid
                wall.isTapped.shouldBeTrue()
                vehicleUpdate.shouldNotBeNull()
                vehicleUpdate.cardTypesList shouldContain CardType.Creature
                vehicleUpdateGsm.update shouldBe GameStateUpdate.SendAndRecord
                vehicleUpdateGsm.zonesList.flatMap { it.objectInstanceIdsList } shouldNotContain sourceIid
                vehicleUpdateGsm.diffDeletedInstanceIdsList shouldContain sourceIid
                vehicleUpdateGsm.annotationsList.map { it.typeList.first() } shouldBe
                    listOf(
                        AnnotationType.ResolutionStart,
                        AnnotationType.LayeredEffectCreated,
                        AnnotationType.ResolutionComplete,
                        AnnotationType.AbilityInstanceDeleted,
                        AnnotationType.ShouldntPlay,
                    )
                layerCreated.shouldNotBeNull()
                layerCreated.affectorId shouldBe sourceIid
                modifiedType.shouldNotBeNull()
                modifiedType.affectorId shouldBe vehicleIid
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single { it.name == "Brute Suit" }
                    .isCreature
                    .shouldBeTrue()
            }
        }
    })

private val TOKEN_VEHICLE_PUZZLE =
    """
    [metadata]
    Name:Token crew
    Goal:Crew The Blackjack.
    Turns:2
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=Setzer, Wandering Gambler
    humanbattlefield=Swamp;Mountain;Mountain;Craw Wurm
    humanlibrary=Island;Island;Island
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

/** Cast Setzer and return The Blackjack token his enter trigger creates. */
private fun MatchFlowHarness.castSetzerForBlackjack(): Card {
    castSpellByName("Setzer, Wandering Gambler").shouldBeTrue()
    passUntil(maxPasses = 6) { beOnBattlefieldOf(human).test("The Blackjack").passed() }.shouldBeTrue()
    return human.battlefield.card("The Blackjack").also { it.isToken.shouldBeTrue() }
}

package leyline.game.mapping

import forge.game.ability.AbilityFactory
import forge.game.ability.AbilityKey
import forge.game.ability.AbilityUtils
import forge.game.phase.PhaseType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.types.ForgeCardId
import leyline.game.snapshot.SnapshotCapture
import leyline.testkit.BoardTest
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class ActivatedActionEmitterTest :
    BoardTest({
        val colors = setOf(ManaColor.White_afc9, ManaColor.Blue_afc9, ManaColor.Black_afc9, ManaColor.Red_afc9, ManaColor.Green_afc9)
        for ((name, expected) in listOf(
            "Utopia Mycon" to colors,
            "Birds of Paradise" to colors,
            "Lotus Petal" to colors,
            "Elves of Deep Shadow" to setOf(ManaColor.Black_afc9),
            "Wastes" to setOf(ManaColor.Colorless_afc9),
            "Noble Hierarch" to setOf(ManaColor.White_afc9, ManaColor.Blue_afc9, ManaColor.Green_afc9),
        )) {
            test("$name publishes its produced colors without generic or extra choices") {
                val board = startWithBoard { _, player, _ -> addCard(name, player, ZoneType.Battlefield) }
                val source = board.human.battlefield.card(name)
                source.manaAbilities.flatMap { ActivatedActionEmitter.producedManaColors(it) }.toSet() shouldBe expected
            }
        }

        test("abilities a CantBeActivated static forbids are not offered as active") {
            val board =
                startWithBoard { _, player, opponent ->
                    listOf("Forest", "Llanowar Elves", "Kibo, Uktabi Prince").forEach { addCard(it, player, ZoneType.Battlefield) }
                    addCard("Swamp", player, ZoneType.Battlefield)
                    addCard("Swamp", player, ZoneType.Battlefield)
                    addCard("Street Wraith", player, ZoneType.Hand)
                    addCard("Dregscape Zombie", player, ZoneType.Graveyard)
                    addCard("Linvala, Keeper of Silence", opponent, ZoneType.Battlefield)
                    listOf("Street Wraith", "Dregscape Zombie").forEach { name ->
                        addCard("Pithing Needle", opponent, ZoneType.Battlefield).addNamedCard(name)
                    }
                }
            val request = board.actions()
            val source = board.ai.battlefield.iid("Linvala, Keeper of Silence")
            for (name in listOf("Llanowar Elves", "Kibo, Uktabi Prince")) {
                val iid = board.human.battlefield.iid(name)
                request.inactiveActionsList.any { it.instanceId == iid && it.disqualifyingSourceId == source } shouldBe true
            }
            val offered =
                request
                    .actionsList
                    .filter { it.actionType == ActionType.ActivateMana || it.actionType == ActionType.Activate_add3 }
                    .map { it.instanceId }
                    .toSet()

            assertSoftly {
                (board.human.battlefield.iid("Forest") in offered) shouldBe true
                (board.human.battlefield.iid("Llanowar Elves") in offered) shouldBe false
                (board.human.battlefield.iid("Kibo, Uktabi Prince") in offered) shouldBe false
                (board.human.hand.iid("Street Wraith") in offered) shouldBe false
                (board.human.graveyard.iid("Dregscape Zombie") in offered) shouldBe false
            }
        }

        test("a public prohibition explains only the affected activation") {
            val board =
                startWithBoard { _, human, ai ->
                    addCard("Llanowar Elves", human, ZoneType.Battlefield).isTapped = true
                    addCard("Linvala, Keeper of Silence", ai, ZoneType.Battlefield)
                    addCard("Mind Stone", human, ZoneType.Battlefield)
                    addCard("Pithing Needle", ai, ZoneType.Battlefield).addNamedCard("Mind Stone")
                    addCard("Forest", human, ZoneType.Battlefield).isTapped = true
                }
            val request = board.actions()
            val elves = board.human.battlefield.iid("Llanowar Elves")
            val stone = board.human.battlefield.iid("Mind Stone")
            val forest = board.human.battlefield.iid("Forest")
            assertSoftly {
                request.inactiveActionsList.single { it.instanceId == elves }.disqualifyingSourceId shouldBe
                    board.ai.battlefield.iid("Linvala, Keeper of Silence")
                request.inactiveActionsList.single { it.instanceId == stone }.disqualifyingSourceId shouldBe
                    board.ai.battlefield.iid("Pithing Needle")
                request.actionsList.single { it.instanceId == stone }.actionType shouldBe ActionType.ActivateMana
                request.inactiveActionsList.single { it.instanceId == forest }.disqualifyingSourceId shouldBe 0
            }
        }

        test("an unfunded equip lists no source and timing alone does not list equip") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Silver-Inlaid Dagger", human, ZoneType.Battlefield)
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val dagger = board.human.battlefield.iid("Silver-Inlaid Dagger")
            val unfunded = board.actions()
            assertSoftly {
                unfunded.actionsList.none { it.instanceId == dagger } shouldBe true
                unfunded.inactiveActionsList.single { it.instanceId == dagger }.disqualifyingSourceId shouldBe 0
            }

            repeat(2) { board.addCard("Forest", board.human) }
            board
                .actions()
                .actionsList
                .single { it.instanceId == dagger }
                .actionType shouldBe ActionType.Activate_add3
            board.game.phaseHandler.devModeSet(PhaseType.UPKEEP, board.human)
            val untimely = board.actions()
            assertSoftly {
                untimely.actionsList.none { it.instanceId == dagger } shouldBe true
                untimely.inactiveActionsList.none { it.instanceId == dagger } shouldBe true
            }
        }

        test("an unset entry color gives no active mana offer") {
            val name = "Shimmerdrift Vale"
            val board = startWithBoard { _, player, _ -> addCard(name, player, ZoneType.Battlefield) }
            val source = board.human.battlefield.card(name)
            source.hasChosenColor() shouldBe false
            val iid = board.human.battlefield.iid(name)
            board.actions().actionsList.none { it.actionType == ActionType.ActivateMana && it.instanceId == iid } shouldBe true
        }

        test("resolution-granted mana ability keeps an identity distinct from the printed basic ability") {
            var landForgeId = 0
            val (b, game, _) =
                startWithBoard { game, human, _ ->
                    val donor = addCard("Topsoil Turner", human, ZoneType.Battlefield)
                    val hand = addCard("Snow-Covered Forest", human, ZoneType.Hand)
                    val effect = AbilityFactory.getAbility(donor.getSVar("TrigAnimateAll"), donor)
                    effect.activatingPlayer = human
                    AbilityUtils.resolve(effect)
                    landForgeId = game.action.moveToPlay(hand, effect, AbilityKey.newMap()).id
                }

            val projection = ActionMapper.buildProjectionFromSnapshot(1, SnapshotCapture.run(game, b, "test", 0), b)
            val landInstanceId = b.getOrAllocInstanceId(ForgeCardId(landForgeId)).value
            val offers =
                projection.offers.filter {
                    it.action.actionType == ActionType.ActivateMana && it.action.instanceId == landInstanceId
                }
            val byAmount =
                offers.associateBy {
                    it.command
                        .shouldBeInstanceOf<PlayerAction.ActivateMana>()
                        .ability
                        ?.getParamOrDefault("Amount", "1")
                }
            val printed = checkNotNull(byAmount["1"]).action
            val granted = checkNotNull(byAmount["2"]).action

            assertSoftly {
                offers.size shouldBe 2
                b.abilityIdentities.ledger.ambiguousCatalogs() shouldBe emptyMap()
                printed.abilityGrpId shouldBe 1005
                granted.abilityGrpId shouldNotBe 0
                granted.abilityGrpId shouldNotBe printed.abilityGrpId
                // The granted ability has no row on the object, so its offer names none.
                granted.uniqueAbilityId shouldBe 0
                printed.uniqueAbilityId shouldNotBe 0
            }
            val grantedAbility = checkNotNull(byAmount["2"]?.command?.shouldBeInstanceOf<PlayerAction.ActivateMana>()?.ability)
            val stackCopy = grantedAbility.copy().also { it.setOriginalAbility(grantedAbility) }
            b.resolveAbilityIdentity(stackCopy.hostCard, stackCopy)?.abilityGrpId shouldBe granted.abilityGrpId
        }
    })

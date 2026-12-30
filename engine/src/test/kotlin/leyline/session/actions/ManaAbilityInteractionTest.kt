package leyline.session.actions

import forge.card.MagicColor
import forge.card.mana.ManaAtom
import forge.game.card.CounterEnumType
import forge.game.phase.PhaseType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.bridge.types.StaticChoiceIds
import leyline.game.codes.DetailKeys
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.annotationsOfType
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.SelectionListType
import wotc.mtgo.gre.external.messaging.Messages.StaticList

class ManaAbilityInteractionTest :
    SessionTest({
        session(
            "Mana Cache lets the priority player float mana from an opponent's permanent",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                aibattlefield=Mana Cache|Counters:CHARGE=1;Mountain
                humanlibrary=Forest
                ailibrary=Mountain
            """,
        ) {
            val cacheId = ai.battlefield.iid("Mana Cache")
            val offer =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.actionType == ActionType.ActivateMana }
            offer.instanceId shouldBe cacheId

            submitAction(offer)
            // protocol: UserActionTaken.seat-affector
            val floated =
                allMessages.annotationsOfType(AnnotationType.UserActionTaken).single {
                    it.detailInt(DetailKeys.ACTION_TYPE) == ActionType.ActivateMana.number
                }
            assertSoftly {
                ai.battlefield.card("Mana Cache").getCounters(CounterEnumType.CHARGE) shouldBe 0
                human.manaPool.getAmountOfColor(ManaAtom.COLORLESS.toByte()) shouldBe 1
                ai.manaPool.totalMana() shouldBe 0
                floated.affectorId shouldBe 1
                floated.detailInt(DetailKeys.ABILITY_GRP_ID) shouldBe offer.abilityGrpId
            }
        }

        session(
            "Throne of Eldraine offers four mana of the chosen color and still offers its draw ability",
            fullControl = true,
            puzzle = """
                [metadata]
                Name:Chosen Color Mana
                Goal:Survive
                Turns:4

                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Throne of Eldraine;Murmuring Mystic;Solemn Simulacrum
                humanbattlefield=Plains;Plains;Plains;Plains;Plains;Island;Island;Island
                humanlibrary=Island;Island;Island;Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain;Mountain
            """,
        ) {
            // protocol: Activate_Mana.offer-identity, Activate_Mana.chosen-color-count
            castSpellByName("Throne of Eldraine").shouldBeTrue()
            val choice =
                after {
                    passUntil(maxPasses = 5) { pendingPrompt()?.hasSelectNReq() == true }.shouldBeTrue()
                }.expectOneSelectNReq()
            choice.staticList shouldBe StaticList.Colors
            respondToSelectN(listOf(checkNotNull(StaticChoiceIds.colorIdForMask(MagicColor.BLUE))))
            val iid = human.battlefield.iid("Throne of Eldraine")
            val offer =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.actionType == ActionType.ActivateMana && it.instanceId == iid }
            val payment = offer.manaPaymentOptionsList.single()
            val mana = payment.manaList.single()
            val selection = offer.manaSelectionsList.single()
            val fixedOption = selection.optionsList.single()
            val selectedMana = fixedOption.manaList.single()
            assertSoftly {
                offer.abilityGrpId shouldBeGreaterThan 0
                mana.abilityGrpId shouldBe offer.abilityGrpId
                mana.srcInstanceId shouldBe iid
                mana.color shouldBe ManaColor.Blue_afc9
                mana.count shouldBe 4
                selection.instanceId shouldBe iid
                selection.abilityGrpId shouldBe offer.abilityGrpId
                selection.selectionCount shouldBe 0
                fixedOption.selectedColor shouldBe ManaColor.None_afc9
                selectedMana.color shouldBe ManaColor.Blue_afc9
                selectedMana.count shouldBe 4
            }
            submitAction(offer)
            human.manaPool.getAmountOfColor(MagicColor.BLUE) shouldBe 4
            val solemnId = human.hand.iid("Solemn Simulacrum")
            val casting = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq
            casting.inactiveActionsList.any { it.actionType == ActionType.Cast && it.instanceId == solemnId }.shouldBeTrue()
            resolveSpell("Murmuring Mystic").shouldBeTrue()
            human.battlefield.card("Murmuring Mystic")
            human.manaPool.totalMana() shouldBe 0

            passUntilTurn(3)
            passUntil(maxPasses = 10) { game().phaseHandler.phase == PhaseType.MAIN1 }.shouldBeTrue()
            turn() shouldBe 3
            val draw =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.actionType == ActionType.Activate_add3 && it.instanceId == iid }
            val beforeDraw = human.getZone(ZoneType.Hand).size()
            submitAction(draw)
            passUntil(maxPasses = 5) { game().stack.isEmpty }.shouldBeTrue()
            human.getZone(ZoneType.Hand).size() shouldBe beforeDraw + 2
        }

        session(
            "reveal mana activation retains the chosen hand cards and produces their amount",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Ornithopter;Sol Ring
                humanbattlefield=Metalworker;Forest
                humanlibrary=Forest;Forest
                ailibrary=Mountain;Mountain
            """,
        ) {
            val source = human.battlefield.card("Metalworker")
            val revealed = human.hand.iid("Ornithopter")
            after { activateMana("Metalworker").shouldBeTrue() }.expectOneSelectNReq()
            respondToSelectN(listOf(revealed))
            assertSoftly {
                source.isTapped.shouldBeTrue()
                human.manaPool.getAmountOfColor(ManaAtom.COLORLESS.toByte()) shouldBe 2
                human.hand.card("Ornithopter")
                human.hand.card("Sol Ring")
                source.remembered.none().shouldBeTrue()
            }
        }

        session(
            "manual activation with a counter-removal X cost asks for X and adds that much mana",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Rushwood Grove|Counters:STORAGE=3
                humanlibrary=Forest;Forest
                ailibrary=Mountain;Mountain
            """,
        ) {
            val grove = human.battlefield.card("Rushwood Grove")
            holdNextNumericInput()
            activateMana("Rushwood Grove").shouldBeTrue()
            val prompt = allMessages.last { it.hasNumericInputReq() }.numericInputReq
            assertSoftly {
                prompt.minValue shouldBe 0
                prompt.maxValue shouldBe 3
            }
            respondToNumericInput(2)
            assertSoftly {
                grove.isTapped.shouldBeTrue()
                grove.getCounters(CounterEnumType.STORAGE) shouldBe 1
                human.manaPool.getAmountOfColor(MagicColor.GREEN) shouldBe 2
                human.manaPool.totalMana() shouldBe 2
            }
        }

        session(
            "manual tap of an enchanted land asks the aura's extra mana color",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Forest|Id:7;Fertile Ground|AttachedTo:7
                humanhand=Opt
                humanlibrary=Forest;Forest
                ailibrary=Mountain;Mountain
            """,
        ) {
            val choice = after { activateMana("Forest").shouldBeTrue() }.expectOneSelectNReq()
            choice.staticList shouldBe StaticList.Colors
            respondToSelectN(listOf(checkNotNull(StaticChoiceIds.colorIdForMask(MagicColor.BLUE))))
            assertSoftly {
                human.battlefield
                    .card("Forest")
                    .isTapped
                    .shouldBeTrue()
                human.manaPool.getAmountOfColor(MagicColor.GREEN) shouldBe 1
                human.manaPool.getAmountOfColor(MagicColor.BLUE) shouldBe 1
                human.manaPool.totalMana() shouldBe 2
            }
        }

        session(
            "a mana trigger's color choice offers only the colors the tapped permanent produced",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Kinnan, Bonder Prodigy;Faeburrow Elder
                humanlibrary=Forest;Forest
                ailibrary=Mountain;Mountain
            """,
        ) {
            val choice = after { activateMana("Faeburrow Elder").shouldBeTrue() }.expectOneSelectNReq()
            val white = checkNotNull(StaticChoiceIds.colorIdForMask(MagicColor.WHITE))
            assertSoftly {
                choice.listType shouldBe SelectionListType.StaticSubset
                choice.staticList shouldBe StaticList.CardColors
                choice.idsList.sorted() shouldBe
                    listOf(
                        MagicColor.WHITE,
                        MagicColor.BLUE,
                        MagicColor.GREEN,
                    ).map { checkNotNull(StaticChoiceIds.colorIdForMask(it)) }.sorted()
            }
            respondToSelectN(listOf(white))
            assertSoftly {
                human.manaPool.getAmountOfColor(MagicColor.WHITE) shouldBe 2
                human.manaPool.getAmountOfColor(MagicColor.BLUE) shouldBe 1
                human.manaPool.getAmountOfColor(MagicColor.GREEN) shouldBe 1
                human.manaPool.totalMana() shouldBe 4
            }
        }

        session(
            "recipient mana activation gives mana only to the chosen player",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Victory Chimes;Forest
                humanlibrary=Forest;Forest
                ailibrary=Mountain;Mountain
            """,
        ) {
            activateMana("Victory Chimes").shouldBeTrue()
            passUntil(maxPasses = 5) { allMessages.any { it.hasSelectTargetsReq() } }.shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))
            assertSoftly {
                human.battlefield
                    .card("Victory Chimes")
                    .isTapped
                    .shouldBeTrue()
                human.manaPool.totalMana() shouldBe 0
                ai.manaPool.getAmountOfColor(ManaAtom.COLORLESS.toByte()) shouldBe 1
            }
        }

        session(
            "a once-each-turn mana ability is offered again only on its controller's next turn",
            fullControl = true,
            puzzle = """
                [metadata]
                Name:Once Each Turn Mana
                Goal:Survive
                Turns:4
                Difficulty:Easy
                Description:Vivi Ornitier's mana ability is offered once on each of its controller's turns.

                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Vivi Ornitier|Counters:P1P1=1;Island
                humanlibrary=Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain
            """,
        ) {
            val vivi = human.battlefield.card("Vivi Ornitier")
            val firstActivation = activateMana("Vivi Ornitier", selectedColor = ManaColor.Red_afc9)
            val redAfterFirst = human.manaPool.getAmountOfColor(MagicColor.RED)
            val viviTappedAfterFirst = vivi.isTapped
            val secondActivation = activateMana("Vivi Ornitier")
            val islandThisTurn = activateMana("Island")

            passUntilTurn(3)
            val reachedMain = passUntil(maxPasses = 10) { game().phaseHandler.phase == PhaseType.MAIN1 }
            val nextTurnActivation = activateMana("Vivi Ornitier", selectedColor = ManaColor.Blue_afc9)
            val islandNextTurn = activateMana("Island")
            val blueNextTurn = human.manaPool.getAmountOfColor(MagicColor.BLUE)
            val repeatNextTurn = activateMana("Vivi Ornitier")

            assertSoftly {
                listOf(firstActivation, secondActivation, islandThisTurn) shouldBe listOf(true, false, true)
                redAfterFirst shouldBe 1
                viviTappedAfterFirst shouldBe false
                reachedMain shouldBe true
                listOf(nextTurnActivation, islandNextTurn, repeatNextTurn) shouldBe listOf(true, true, false)
                blueNextTurn shouldBe 2
            }
        }

        session(
            "a once-each-turn mana ability without a tap cost is not offered twice in a turn",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Wall of Roots
                humanlibrary=Forest;Forest
                ailibrary=Mountain;Mountain
            """,
        ) {
            val first = activateMana("Wall of Roots")
            val green = human.manaPool.getAmountOfColor(MagicColor.GREEN)
            val second = activateMana("Wall of Roots")
            assertSoftly {
                listOf(first, second) shouldBe listOf(true, false)
                green shouldBe 1
            }
        }

        session(
            "spending mana from an ability without a tap cost does not show its source tapping",
            fullControl = true,
            puzzle = """
                [metadata]
                Name:Untapped Mana Source Payment
                Goal:Survive
                Turns:2
                Difficulty:Easy
                Description:Vivi Ornitier's mana pays for Opt while Vivi stays untapped.

                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Vivi Ornitier|Counters:P1P1=1
                humanhand=Opt
                humanlibrary=Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain
            """,
        ) {
            val vivi = human.battlefield.card("Vivi Ornitier")
            val viviIid = bridge.instanceId(vivi)
            val activated = activateMana("Vivi Ornitier", selectedColor = ManaColor.Blue_afc9)
            val cast = castSpellByName("Opt")
            val annotations = allMessages.filter { it.hasGameStateMessage() }.flatMap { it.gameStateMessage.annotationsList }
            assertSoftly {
                listOf(activated, cast) shouldBe listOf(true, true)
                annotations.count { AnnotationType.ManaPaid in it.typeList && it.affectorId == viviIid } shouldBe 1
                annotations
                    .count { AnnotationType.TappedUntappedPermanent in it.typeList && viviIid in it.affectedIdsList } shouldBe 0
                vivi.isTapped shouldBe false
            }
        }

        session(
            "devotion mana activation pays its cost and retains the selected color",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Nykthos, Shrine to Nyx;Swamp;Swamp;Walking Corpse;Vampire Nighthawk
                humanlibrary=Forest;Forest
                ailibrary=Mountain;Mountain
            """,
        ) {
            val choice = after { activateMana("Nykthos, Shrine to Nyx", abilityIndex = 1).shouldBeTrue() }.expectOneSelectNReq()
            choice.staticList shouldBe StaticList.Colors
            respondToSelectN(listOf(3))
            assertSoftly {
                human.battlefield
                    .card("Nykthos, Shrine to Nyx")
                    .isTapped
                    .shouldBeTrue()
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { it.name == "Swamp" }
                    .all { it.isTapped }
                    .shouldBeTrue()
                human.manaPool.getAmountOfColor(MagicColor.BLACK) shouldBe 3
                human.manaPool.totalMana() shouldBe 3
                human.battlefield
                    .card("Nykthos, Shrine to Nyx")
                    .hasChosenColor()
                    .shouldBeFalse()
            }
        }
    })

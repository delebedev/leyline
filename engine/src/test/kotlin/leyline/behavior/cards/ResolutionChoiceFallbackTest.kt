package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.bridge.handoff.TargetingInteractionKind
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beInHandOf
import leyline.testkit.beOnBattlefieldOf
import leyline.testkit.cancelActionReq
import leyline.testkit.promptOptionGaps
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.IdType
import wotc.mtgo.gre.external.messaging.Messages.SelectionContext
import wotc.mtgo.gre.external.messaging.Messages.SelectionListType
import wotc.mtgo.gre.external.messaging.Messages.StaticList

/** Resolution choices without a dedicated prompt are asked over the options the player can be shown. */
class ResolutionChoiceFallbackTest :
    SessionTest({
        session(
            "Creeping Renaissance asks for a permanent type and returns the chosen cards",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Forest;Forest;Forest;Forest;Forest;Forest;Forest
                humanhand=Creeping Renaissance
                humangraveyard=Grizzly Bears;Forest;Pacifism;Lightning Bolt
                humanlibrary=Forest;Forest;Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val req = castSpellUntilSelectNReq("Creeping Renaissance")
            assertSoftly {
                req.staticList shouldBe StaticList.CardTypes
                // Forge's domain also holds Stickers, which is no card type; leaving it out is not a gap.
                bridge.promptOptionGaps() shouldBe emptyList()
                req.idsList shouldContainExactlyInAnyOrder
                    listOf(
                        CardType.Artifact_a80b,
                        CardType.Battle,
                        CardType.Conspiracy,
                        CardType.Creature,
                        CardType.Dungeon,
                        CardType.Enchantment,
                        CardType.Land_a80b,
                        CardType.Phenomenon,
                        CardType.Plane,
                        CardType.Planeswalker,
                        CardType.Scheme,
                        CardType.Vanguard_a80b,
                    ).map { it.number }
                req.minSel shouldBe 1
                req.maxSel shouldBe 1
            }
            respondToSelectN(listOf(CardType.Creature.number))
            passUntilResolved()
            assertSoftly {
                "Grizzly Bears" should beInHandOf(human)
                listOf("Forest", "Pacifism", "Lightning Bolt", "Creeping Renaissance").forEach { it should beInGraveyardOf(human) }
                game().stackZone.size() shouldBe 0
            }
        }

        session(
            "Circle of Protection: Red asks for a red source without section headers",
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Circle of Protection: Red;Plains;Plains
            humanlibrary=Plains;Plains;Plains;Plains;Plains
            aibattlefield=Raging Goblin;Goblin Piker
            ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
            """.trimIndent(),
            fullControl = true,
        ) {
            activateAbility("Circle of Protection: Red").shouldBeTrue()
            passUntil(maxPasses = 10) {
                bridge.cutCoordinator.targeting
                    .current()
                    ?.kind ==
                    TargetingInteractionKind.CompatibilityCostSelection
            }.shouldBeTrue()
            val req = allMessages.last { it.hasSelectTargetsReq() }.selectTargetsReq
            val offered =
                req.targetsList
                    .single()
                    .targetsList
                    .map { it.targetInstanceId }
            val piker = ai.battlefield.iid("Goblin Piker")
            offered shouldContainExactlyInAnyOrder listOf(ai.battlefield.iid("Raging Goblin"), piker)
            selectTargets(listOf(piker))
            passUntil(maxPasses = 10) { game().stackZone.size() == 0 }.shouldBeTrue()
            assertSoftly {
                bridge.hasPendingNonActionInteraction() shouldBe false
                human.getZone(ZoneType.Command).cards.any { it.name.contains("Circle of Protection") } shouldBe true
            }
        }

        // Seed 1 rolls 4 or 5, the branch that deals damage to a creature or player.
        session(
            "Comet, Stellar Pup asks which creature or player takes the damage",
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Comet, Stellar Pup|Counters:LOYALTY=5;Wall of Stone
            humanlibrary=Plains;Plains;Plains;Plains;Plains
            aibattlefield=Wall of Roots
            ailibrary=Forest;Forest;Forest;Forest;Forest
            """.trimIndent(),
            seed = 1L,
            fullControl = true,
        ) {
            activateAbility("Comet, Stellar Pup").shouldBeTrue()
            passPriority()
            passUntil(maxPasses = 10) {
                bridge.cutCoordinator.targeting
                    .current()
                    ?.kind ==
                    TargetingInteractionKind.CompatibilityCostSelection
            }.shouldBeTrue()
            val req = allMessages.last { it.hasSelectTargetsReq() }.selectTargetsReq
            val wallOfRoots = ai.battlefield.iid("Wall of Roots")
            req.targetsList
                .single()
                .targetsList
                .map { it.targetInstanceId } shouldContainExactlyInAnyOrder
                listOf(human.battlefield.iid("Wall of Stone"), wallOfRoots, 1, 2)
            selectTargets(listOf(wallOfRoots))
            passUntil(maxPasses = 10) { game().stackZone.size() == 0 }.shouldBeTrue()
            val comet = human.battlefield.card("Comet, Stellar Pup")
            assertSoftly {
                "Wall of Roots" should beInGraveyardOf(ai)
                human.battlefield.card("Wall of Stone").damage shouldBe 0
                comet.currentLoyalty shouldBe 3
            }
        }

        // SelectNReq.md, Definitions: cards outside the game have no object, so they are offered by grpId.
        session(
            "Adaptive Armorer's spellbook draft offers the candidates by card definition and puts the chosen one onto the battlefield",
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Plains;Plains;Plains;Plains
            humanhand=Adaptive Armorer
            humanlibrary=Plains;Plains;Plains;Plains;Plains
            ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
            """.trimIndent(),
        ) {
            val req = castSpellUntilSelectNReq("Adaptive Armorer")
            val offered = req.idsList.map { bridge.cardRepository.findNameByGrpId(it) }
            val stackIds =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.zonesList }
                    .last { it.zoneId == ZoneIds.STACK }
                    .objectInstanceIdsList
            assertSoftly {
                req.context shouldBe SelectionContext.Resolution_a163
                req.listType shouldBe SelectionListType.Dynamic
                req.idType shouldBe IdType.CardGrpId
                req.minSel shouldBe 1
                req.maxSel shouldBe 1
                offered.filterNotNull() shouldHaveSize 3
                // The draft trigger resolving on the stack is the source, as for the dungeon choice.
                stackIds shouldContain req.sourceId
                bridge.promptOptionGaps().shouldBeEmpty()
            }
            respondToSelectN(listOf(req.idsList.last()))
            passUntilResolved()
            checkNotNull(offered.last()) should beOnBattlefieldOf(human)
        }

        session(
            "a villainous choice a resolving trigger's sub-ability asks names the trigger",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Shock
                humanbattlefield=Mountain
                humanlibrary=Island;Island;Island
                aibattlefield=The Master, Gallifrey's End;Ornithopter
                ailibrary=Island;Island;Island
                """.trimIndent(),
            fullControl = true,
        ) {
            castSpellUntilSelectTargetsReq("Shock")
            selectTargets(listOf(ai.battlefield.iid("Ornithopter")))
            passUntil(maxPasses = 12) { allMessages.any { it.hasSelectNReq() } } shouldBe true
            val choice = lastSelectNReq()
            val stack =
                allMessages
                    .last { message ->
                        message.hasGameStateMessage() &&
                            message.gameStateMessage.zonesList.any { it.zoneId == ZoneIds.STACK }
                    }.gameStateMessage.zonesList
                    .single { it.zoneId == ZoneIds.STACK }
                    .objectInstanceIdsList
            val labels = choice.prompt.parametersList.map { it.stringValue }
            respondToSelectN(listOf(labels.indexOfFirst { "loses 4 life" in it } + 1))
            passUntil(maxPasses = 8) { game().stack.isEmpty }

            assertSoftly {
                stack shouldContain choice.sourceId
                human.life shouldBe 16
                ai.exile.card("Ornithopter")
            }
        }

        // The caster and three opponents, so naming an opponent is a real choice.
        fun tablePuzzle(
            hand: String,
            lands: String,
            graveyard: String = "",
        ) = """
            [metadata]
            Name:Choose an opponent
            Players:4
            Goal:Win
            Turns:1

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            p2life=20
            p3life=20
            humanhand=$hand
            humanbattlefield=$lands
            humangraveyard=$graveyard
            humanlibrary=Swamp;Swamp;Swamp
            aibattlefield=Grizzly Bears
            ailibrary=Island;Island;Island
            p2library=Forest;Forest;Forest
            p3library=Mountain;Mountain;Mountain
            """.trimIndent()

        session(
            "Revive the Fallen's clash opponent cannot be cancelled",
            puzzle = tablePuzzle("Revive the Fallen", "Swamp;Swamp", graveyard = "Walking Corpse"),
            fullControl = true,
        ) {
            castSpellUntilSelectTargetsReq("Revive the Fallen")
            cancelAction()
            human.hand.card("Revive the Fallen").name shouldBe "Revive the Fallen"
            game().stackZone.size() shouldBe 0

            castSpellUntilSelectTargetsReq("Revive the Fallen")
            selectTargets(listOf(human.graveyard.iid("Walking Corpse")))
            passUntil(maxPasses = 10) {
                bridge.cutCoordinator.targeting
                    .current()
                    ?.kind ==
                    TargetingInteractionKind.CompatibilityCostSelection
            }.shouldBeTrue()
            val prompt = allMessages.last { it.hasSelectTargetsReq() }
            assertSoftly {
                prompt.allowCancel shouldBe AllowCancel.No_a526
                prompt.allowUndo shouldBe false
            }

            // A refused cancel publishes nothing, so send it without waiting for a reply.
            send(submitWithGsId(cancelActionReq()))
            assertSoftly {
                bridge.cutCoordinator.targeting
                    .current()
                    ?.kind shouldBe TargetingInteractionKind.CompatibilityCostSelection
                game().stackZone.size() shouldBe 1
            }

            selectTargets(listOf(2))
            passUntil(maxPasses = 10) { game().stackZone.size() == 0 }.shouldBeTrue()
            "Walking Corpse" should beInHandOf(human)
        }

        session(
            "cancelling the choice of an opponent for a promised gift withdraws the cast",
            puzzle = tablePuzzle("Into the Flood Maw", "Island"),
            fullControl = true,
        ) {
            val options = castSpellUntilCastingTimeOptionsReq("Into the Flood Maw").castingTimeOptionReqList
            respondToOptionalCost(options.first { it.castingTimeOptionType != CastingTimeOptionType.Done }.ctoId)
            val prompt = allMessages.last { it.hasSelectTargetsReq() }
            prompt.allowCancel shouldBe AllowCancel.Abort

            cancelAction()
            assertSoftly {
                human.hand.card("Into the Flood Maw").name shouldBe "Into the Flood Maw"
                game().stackZone.size() shouldBe 0
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
            }
        }

        session(
            "cancelling the choice of who targets for an ability withdraws the activation",
            puzzle = tablePuzzle("", "Cuombajj Witches"),
            fullControl = true,
        ) {
            activateAbility("Cuombajj Witches").shouldBeTrue()
            selectTargets(listOf(2))
            passUntil(maxPasses = 10) {
                bridge.cutCoordinator.targeting
                    .current()
                    ?.kind ==
                    TargetingInteractionKind.CompatibilityCostSelection
            }.shouldBeTrue()
            allMessages.last { it.hasSelectTargetsReq() }.allowCancel shouldBe AllowCancel.Abort

            cancelAction()
            assertSoftly {
                game().stackZone.size() shouldBe 0
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single()
                    .isTapped shouldBe false
            }
        }

        session(
            "a mana ability's choice of player cannot be cancelled",
            puzzle = tablePuzzle("", "Spectral Searchlight"),
            fullControl = true,
        ) {
            check(activateMana("Spectral Searchlight"))
            passUntil(maxPasses = 10) { allMessages.any { it.hasSelectTargetsReq() } }.shouldBeTrue()
            allMessages.last { it.hasSelectTargetsReq() }.allowCancel shouldBe AllowCancel.No_a526

            // A refused cancel publishes nothing, so send it without waiting for a reply.
            send(submitWithGsId(cancelActionReq()))
            bridge.cutCoordinator.targeting
                .current()
                ?.kind shouldBe TargetingInteractionKind.CompatibilityCostSelection

            selectTargets(listOf(2))
            passUntil(maxPasses = 10) { ai.manaPool.totalMana() == 1 }.shouldBeTrue()
        }

        session(
            "cancelling the choice of who picks Misfortune's mode withdraws the cast",
            puzzle = tablePuzzle("Misfortune", "Swamp;Swamp;Mountain;Forest"),
            fullControl = true,
        ) {
            castSpellUntilSelectTargetsReq("Misfortune")
            allMessages.last { it.hasSelectTargetsReq() }.allowCancel shouldBe AllowCancel.Abort

            cancelAction()
            assertSoftly {
                human.hand.card("Misfortune").name shouldBe "Misfortune"
                game().stackZone.size() shouldBe 0
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
                game().isGameOver shouldBe false
            }
        }
    })

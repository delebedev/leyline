package leyline.bridge

import forge.card.CardStateName
import forge.game.GameActionUtil
import forge.game.spellability.LandAbility
import forge.game.spellability.OptionalCost
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.bridge.coord.OfferDiffProbe
import leyline.bridge.handoff.GameActionBridge.ActionOffer
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.types.ForgeCardId
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.ActionMapper
import leyline.game.snapshot.SnapshotCapture
import leyline.testkit.BoardTest
import leyline.testkit.lostPlays
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType

class OfferDiffTest :
    BoardTest({
        test("a window that offers every play Forge lists reports no difference") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Mountain", human, ZoneType.Battlefield)
                    addCard("Lightning Bolt", human, ZoneType.Hand)
                    addCard("Mountain", human, ZoneType.Hand)
                }
            board.offerDiff().shouldBeEmpty()
        }

        test("a play Forge lists that the client cannot afford is offered inactive under a named rule") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Mountain", human, ZoneType.Battlefield)
                    addCard("Shivan Dragon", human, ZoneType.Hand)
                }
            val dragon = board.offerDiff().filter { it.card == "Shivan Dragon" }
            assertSoftly {
                dragon.map { it.bucket } shouldBe listOf(OfferDiffBucket.OfferedInactive)
                dragon.single().rule shouldBe OfferDiffRule.InactiveUnaffordable
            }
        }

        test("a Jump-start cast is a named cost variant of the spell Forge lists once") {
            val board =
                startWithBoard { _, human, _ ->
                    repeat(2) { addCard("Island", human, ZoneType.Battlefield) }
                    addCard("Radical Idea", human, ZoneType.Graveyard)
                    addCard("Island", human, ZoneType.Hand)
                }
            val idea = board.offerDiff().filter { it.card == "Radical Idea" }
            assertSoftly {
                idea.map { it.bucket } shouldBe listOf(OfferDiffBucket.OfferedNotInForge)
                idea.single().optionalCosts shouldBe listOf("Jumpstart")
                idea.single().rule shouldBe OfferDiffRule.CostVariantSplit
            }
        }

        test("a spell whose additional costs are all unpayable is a named enumeration gap") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Plains", human, ZoneType.Battlefield)
                    addCard("Dusk Rose Reliquary", human, ZoneType.Hand)
                }
            val reliquary = board.offerDiff().filter { it.card == "Dusk Rose Reliquary" }
            reliquary.map { it.bucket to it.rule } shouldBe
                listOf(OfferDiffBucket.EnumerationGap to OfferDiffRule.NoPayableAdditionalCost)
        }

        test("a spell a can't-be-cast restriction forbids is a named enumeration gap") {
            val board =
                startWithBoard { _, human, _ ->
                    repeat(3) { addCard("Island", human, ZoneType.Battlefield) }
                    addCard("Illusory Angel", human, ZoneType.Hand)
                }
            val angel = board.offerDiff().filter { it.card == "Illusory Angel" }
            angel.map { it.bucket to it.rule } shouldBe listOf(OfferDiffBucket.EnumerationGap to OfferDiffRule.IllegalOnStack)
        }

        test("a play missing from the candidates is an enumeration gap and one the projection drops is a projection drop") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Mountain", human, ZoneType.Battlefield)
                    addCard("Lightning Bolt", human, ZoneType.Hand)
                }
            val forge = OfferDiff.forgeEnumeration(board.game, board.human)
            val bolt = forge.filter { it.hostCard.name == "Lightning Bolt" }
            bolt shouldHaveSize 1

            val notCandidates = OfferDiff.classify(OfferDiff.diff(forge, emptyList(), emptyList(), emptySet(), canExecute = { true }))
            val dropped = OfferDiff.classify(OfferDiff.diff(forge, forge, emptyList(), emptySet(), canExecute = { true }))
            assertSoftly {
                notCandidates.filter { it.card == "Lightning Bolt" }.map { it.bucket to it.rule } shouldContain
                    (OfferDiffBucket.EnumerationGap to null)
                dropped.filter { it.card == "Lightning Bolt" }.map { it.bucket to it.rule } shouldContain
                    (OfferDiffBucket.ProjectionDrop to null)
            }
        }

        test("a dropped ability is not hidden by another ability of the same API type on the card") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Adarkar Wastes", human, ZoneType.Battlefield)
                }
            val forge = OfferDiff.forgeEnumeration(board.game, board.human).filter { it.hostCard.name == "Adarkar Wastes" }
            forge shouldHaveSize 2
            val (kept, dropped) = forge
            val offer =
                ActionOffer(
                    Action.getDefaultInstance(),
                    PlayerAction.ActivateMana(ForgeCardId(kept.hostCard.id), ability = kept),
                )
            val entries = OfferDiff.classify(OfferDiff.diff(forge, forge, listOf(offer), emptySet(), canExecute = { true }))
            assertSoftly {
                entries.map { Triple(it.bucket, it.description, it.rule) } shouldBe
                    listOf(Triple(OfferDiffBucket.ProjectionDrop, dropped.description, null))
            }
        }

        test("a dropped back-face land play is reported though the front face is offered") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Brightclimb Pathway", human, ZoneType.Hand)
                }
            val forge = OfferDiff.forgeEnumeration(board.game, board.human).filter { it.isLandAbility }
            val front = forge.first { it.cardState?.stateName == CardStateName.Original }
            val offer =
                ActionOffer(
                    Action.newBuilder().setActionType(ActionType.Play_add3).build(),
                    PlayerAction.PlayLand(ForgeCardId(front.hostCard.id)),
                )
            val entries = OfferDiff.classify(OfferDiff.diff(forge, forge, listOf(offer), emptySet(), canExecute = { true }))
            assertSoftly {
                forge shouldHaveSize 2
                entries.map { Triple(it.bucket, it.kind, it.rule) } shouldBe
                    listOf(Triple(OfferDiffBucket.ProjectionDrop, OfferDiff.Kind.Land, null))
            }
        }

        test("a land play offered after the land drop is used is offered but not in Forge") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Hand)
                }
            val forest = board.human.hand.card("Forest")
            val land = LandAbility(forest, forest.currentState).also { it.activatingPlayer = board.human }
            board.human.addLandPlayedThisTurn()
            val forge = OfferDiff.forgeEnumeration(board.game, board.human)
            val offer =
                ActionOffer(
                    Action.newBuilder().setActionType(ActionType.Play_add3).build(),
                    PlayerAction.PlayLand(ForgeCardId(forest.id)),
                )
            val entries = OfferDiff.classify(OfferDiff.diff(forge, listOf(land), listOf(offer), emptySet(), canExecute = { true }))
            assertSoftly {
                forge.filter { it.isLandAbility }.shouldBeEmpty()
                entries.map { Triple(it.bucket, it.card, it.rule) } shouldBe
                    listOf(Triple(OfferDiffBucket.OfferedNotInForge, "Forest", null))
            }
        }

        test("a spell whose required additional costs are all unaffordable is offered inactive under a named rule") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Plains", human, ZoneType.Battlefield)
                    addCard("Kinsbaile Aspirant", human, ZoneType.Hand)
                }
            board.offerDiff().filter { it.card == "Kinsbaile Aspirant" }.map { it.bucket to it.rule } shouldBe
                listOf(OfferDiffBucket.OfferedInactive to OfferDiffRule.InactiveUnaffordable)
        }

        test("an unaffordable alternative cast is offered inactive beside the unaffordable printed cast") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Quantum Riddler", human, ZoneType.Hand)
                }
            board.offerDiff().filter { it.card == "Quantum Riddler" }.map { Triple(it.bucket, it.alternativeCost, it.rule) } shouldBe
                listOf(
                    Triple(OfferDiffBucket.OfferedInactive, null, OfferDiffRule.InactiveUnaffordable),
                    Triple(OfferDiffBucket.OfferedInactive, "Warp", OfferDiffRule.InactiveUnaffordable),
                )
        }

        test("inactive Plot and printed Cast each require their own action for each card instance") {
            val name = "Slickshot Show-Off"
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Hand)
                    repeat(2) { addCard(name, human, ZoneType.Hand) }
                }
            val (bridge, game) = board
            val repo = bridge.cardRepository
            val grpId = requireNotNull(repo.findGrpIdByName(name))
            val plotRow = requireNotNull(repo.findKeywordAbilityGrpId(grpId, KeywordAbilityIds.PLOT))
            val otherGrpId = requireNotNull(repo.findGrpIdByName("Railway Brawler"))
            val wrongRow = requireNotNull(repo.findKeywordAbilityGrpId(otherGrpId, KeywordAbilityIds.PLOT))
            val candidates = PriorityActionCandidates.query(game, board.human)
            val projection =
                ActionMapper.buildProjectionFromSnapshot(
                    1,
                    SnapshotCapture.run(game, bridge, "test", 0),
                    bridge,
                    candidates,
                    accountCandidates = true,
                )
            val wire = projection.actions.inactiveActionsList
            val copies = wire.filter { it.actionType == ActionType.Cast && it.grpId == grpId }.groupBy { it.instanceId }
            copies.values shouldHaveSize 2
            copies.values.forEach { it.map(Action::getAlternativeGrpId).toSet() shouldBe setOf(0, plotRow) }

            fun compare(
                actions: List<Action>,
                kind: OfferDiff.Kind,
            ) = OfferDiffProbe
                .compare(
                    bridge,
                    game,
                    board.human,
                    candidates,
                    projection.offers,
                    projection.actions
                        .toBuilder()
                        .clearInactiveActions()
                        .addAllInactiveActions(actions)
                        .build(),
                    projection.accounting,
                ).filter { it.card == name && it.kind == kind }
                .map { it.bucket to it.rule }

            val offered = OfferDiffBucket.OfferedInactive to OfferDiffRule.InactiveUnaffordable
            val dropped = OfferDiffBucket.ProjectionDrop to null
            assertSoftly {
                compare(wire, OfferDiff.Kind.Spell) shouldBe listOf(offered, offered)
                compare(wire, OfferDiff.Kind.Ability) shouldBe listOf(offered, offered)
                for (actions in copies.values) {
                    val printed = actions.single { it.alternativeGrpId == 0 }
                    val plot = actions.single { it.alternativeGrpId == plotRow }
                    val wrongPlot = plot.toBuilder().setAlternativeGrpId(wrongRow).build()
                    compare(wire - plot, OfferDiff.Kind.Ability) shouldContainExactlyInAnyOrder listOf(offered, dropped)
                    compare(wire - plot + wrongPlot, OfferDiff.Kind.Ability) shouldContainExactlyInAnyOrder listOf(offered, dropped)
                    compare(wire - printed, OfferDiff.Kind.Spell) shouldContainExactlyInAnyOrder listOf(offered, dropped)
                }
            }
        }

        test("a card whose only unaffordable cast is dropped entirely is unnamed") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Mountain", human, ZoneType.Battlefield)
                    addCard("Shivan Dragon", human, ZoneType.Hand)
                }
            val forge = OfferDiff.forgeEnumeration(board.game, board.human).filter { it.hostCard.name == "Shivan Dragon" }
            forge shouldHaveSize 1
            val entries = OfferDiff.classify(OfferDiff.diff(forge, forge, emptyList(), emptySet(), canExecute = { false }))
            entries.map { Triple(it.bucket, it.unaffordable, it.rule) } shouldBe
                listOf(Triple(OfferDiffBucket.ProjectionDrop, true, null))
        }

        test("a non-candidate ability listed first cannot take the inactive action of a candidate of the same kind") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Quantum Riddler", human, ZoneType.Hand)
                }
            val forge = OfferDiff.forgeEnumeration(board.game, board.human).filter { it.hostCard.name == "Quantum Riddler" }
            forge.map { it.alternativeCost?.name } shouldBe listOf(null, "Warp")
            val (printed, warp) = forge
            val inactive = listOf(OfferDiff.InactiveOffer(warp.hostCard.id, OfferDiff.Kind.Spell))
            val entries = OfferDiff.classify(OfferDiff.diff(forge, listOf(warp), emptyList(), inactive, canExecute = { false }))
            entries.map { Triple(it.bucket, it.alternativeCost, it.rule) } shouldBe
                listOf(
                    Triple(OfferDiffBucket.EnumerationGap, printed.alternativeCost?.name, null),
                    Triple(OfferDiffBucket.OfferedInactive, "Warp", OfferDiffRule.InactiveUnaffordable),
                )
        }

        fun flashbackBoard(islands: Int) =
            startWithBoard { game, human, _ ->
                repeat(islands) { addCard("Island", human) }
                addCard("Lier, Disciple of the Drowned", human)
                addCard("Think Twice", human, ZoneType.Graveyard)
                game.action.checkStaticAbilities()
            }

        test("neither flashback price hides the loss of the other") {
            val board = flashbackBoard(3)
            val forge = OfferDiff.forgeEnumeration(board.game, board.human).filter { it.hostCard.name == "Think Twice" }
            assertSoftly {
                forge.map { it.payCosts.totalMana.cmc } shouldContainExactlyInAnyOrder listOf(2, 3)
                board.offerDiff().filter { it.card == "Think Twice" }.shouldBeEmpty()
                for (missing in forge) {
                    val kept = forge.single { it !== missing }
                    val offer =
                        ActionOffer(Action.getDefaultInstance(), PlayerAction.CastSpell(ForgeCardId(kept.hostCard.id), ability = kept))
                    val entries = OfferDiff.classify(OfferDiff.diff(forge, forge, listOf(offer), emptySet(), canExecute = { true }))
                    entries.map { Triple(it.bucket, it.ability, it.rule) } shouldBe
                        listOf(Triple(OfferDiffBucket.ProjectionDrop, "Spell Flashback ${missing.payCosts.toSimpleString()}", null))
                }
            }
        }

        test("the three-mana flashback stays visible as inactive beside the active two-mana flashback") {
            val entries = flashbackBoard(2).offerDiff().filter { it.card == "Think Twice" }
            entries.map { it.bucket to it.rule } shouldBe
                listOf(OfferDiffBucket.OfferedInactive to OfferDiffRule.InactiveUnaffordable)
        }

        test("an offered kicked cast does not hide a dropped plain cast") {
            val board =
                startWithBoard { _, human, _ ->
                    repeat(5) { addCard("Mountain", human, ZoneType.Battlefield) }
                    addCard("Burst Lightning", human, ZoneType.Hand)
                }
            val forge = OfferDiff.forgeEnumeration(board.game, board.human).filter { it.hostCard.name == "Burst Lightning" }
            forge shouldHaveSize 1
            val plain = forge.single()
            val kicker = GameActionUtil.getOptionalCostValues(plain).single { it.type == OptionalCost.Kicker1 }
            val kicked = GameActionUtil.addOptionalCosts(plain, listOf(kicker))
            val offer = ActionOffer(Action.getDefaultInstance(), PlayerAction.CastSpell(ForgeCardId(plain.hostCard.id), ability = kicked))
            val entries = OfferDiff.classify(OfferDiff.diff(forge, forge, listOf(offer), emptySet(), canExecute = { true }))
            entries.map { Triple(it.bucket, it.optionalCosts, it.rule) } shouldContain
                Triple(OfferDiffBucket.ProjectionDrop, emptyList<String>(), null)
        }

        test("a spell with required additional costs is matched by its offered variant") {
            val board =
                startWithBoard { _, human, _ ->
                    repeat(3) { addCard("Plains", human, ZoneType.Battlefield) }
                    addCard("Goldmeadow Harrier", human, ZoneType.Battlefield)
                    addCard("Kinsbaile Aspirant", human, ZoneType.Hand)
                }
            val forge = OfferDiff.forgeEnumeration(board.game, board.human).filter { it.hostCard.name == "Kinsbaile Aspirant" }
            forge shouldHaveSize 1
            val variants = GameActionUtil.getAdditionalCostSpell(forge.single())
            variants.shouldHaveSize(2)
            for (variant in variants) {
                val offer =
                    ActionOffer(Action.getDefaultInstance(), PlayerAction.CastSpell(ForgeCardId(variant.hostCard.id), ability = variant))
                val entries = OfferDiff.classify(OfferDiff.diff(forge, forge, listOf(offer), emptySet(), canExecute = { true }))
                entries.map { it.rule } shouldBe listOf(OfferDiffRule.CostVariantSplit)
            }
        }

        test("a land play offered with no candidate and no Forge land ability is offered but not in Forge") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Hand)
                }
            val forest = board.human.hand.card("Forest")
            board.human.addLandPlayedThisTurn()
            val forge = OfferDiff.forgeEnumeration(board.game, board.human)
            val offer =
                ActionOffer(
                    Action.newBuilder().setActionType(ActionType.Play_add3).build(),
                    PlayerAction.PlayLand(ForgeCardId(forest.id)),
                )
            val entries =
                OfferDiff.classify(
                    OfferDiff.diff(forge, emptyList(), listOf(offer), emptySet(), canExecute = { true }, landCard = {
                        forest.takeIf { c ->
                            c.id ==
                                it
                        }
                    }),
                )
            assertSoftly {
                forge.filter { it.isLandAbility }.shouldBeEmpty()
                entries.map { Triple(it.bucket, it.card, it.rule) } shouldBe
                    listOf(Triple(OfferDiffBucket.OfferedNotInForge, "Forest", null))
            }
        }

        test("one mana offer cannot stand in for two equivalent Forge occurrences") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Battlefield)
                }
            val original = OfferDiff.forgeEnumeration(board.game, board.human).single { it.isManaAbility() }
            val abilities = listOf(original, original.copy())
            val offered =
                abilities.map {
                    ActionOffer(Action.getDefaultInstance(), PlayerAction.ActivateMana(ForgeCardId(it.hostCard.id), ability = it))
                }

            fun buckets(
                candidateCount: Int,
                offerCount: Int,
            ) = OfferDiff.diff(abilities, abilities.take(candidateCount), offered.take(offerCount), emptyList(), { true }).map { it.bucket }

            assertSoftly {
                buckets(2, 2).shouldBeEmpty()
                buckets(2, 1) shouldBe listOf(OfferDiffBucket.ProjectionDrop)
                buckets(1, 1) shouldBe listOf(OfferDiffBucket.EnumerationGap)
                OfferDiff.diff(abilities, abilities, List(2) { offered.first() }, emptyList(), { true }).map { it.bucket } shouldBe
                    listOf(OfferDiffBucket.ProjectionDrop)
                OfferDiff.diff(abilities.take(1), abilities, offered, emptyList(), { true }).map { it.bucket } shouldBe
                    listOf(OfferDiffBucket.OfferedNotInForge)
            }
        }

        test("a dropped candidate under a named suppression is named, and one never accounted for is unaccounted") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Mountain", human, ZoneType.Battlefield)
                    addCard("Lightning Bolt", human, ZoneType.Hand)
                    addCard("Shock", human, ZoneType.Hand)
                }
            val candidates = PriorityActionCandidates.query(board.game, board.human)
            val bolt = candidates.forCard(board.human.hand.card("Lightning Bolt")).casts.single()
            val shock = candidates.forCard(board.human.hand.card("Shock")).casts.single()
            val accounting = OfferAccounting().apply { suppress(bolt, OfferSuppression.SameAction) }.result(candidates, emptyList())
            val forge = OfferDiff.forgeEnumeration(board.game, board.human).filter { it.hostCard.name != "Mountain" }
            val entries =
                OfferDiff.classify(
                    OfferDiff.diff(forge, listOf(bolt, shock), emptyList(), emptySet(), canExecute = { true }, accounting = accounting),
                )
            assertSoftly {
                accounting.outcomes.associate { it.first.hostCard.name to it.second }.filterKeys { it != "Mountain" } shouldBe
                    mapOf(
                        "Lightning Bolt" to OfferAccounting.Outcome.Suppressed(OfferSuppression.SameAction),
                        "Shock" to OfferAccounting.Outcome.Unaccounted(),
                    )
                entries.filter { it.card != "Mountain" }.map { Triple(it.card, it.bucket, it.rule) } shouldBe
                    listOf(
                        Triple("Lightning Bolt", OfferDiffBucket.ProjectionDrop, OfferDiffRule.Suppressed),
                        Triple("Shock", OfferDiffBucket.ProjectionDrop, null),
                    )
            }
        }

        test("a Forge-listed play the projection dropped as not playable now stays an unnamed drop") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Mountain", human, ZoneType.Battlefield)
                    addCard("Lightning Bolt", human, ZoneType.Hand)
                }
            val candidates = PriorityActionCandidates.query(board.game, board.human)
            val bolt = candidates.forCard(board.human.hand.card("Lightning Bolt")).casts.single()
            val accounting =
                OfferAccounting(board.human).apply { suppress(bolt, OfferSuppression.NotPlayableNow) }.result(candidates, emptyList())
            val forge = OfferDiff.forgeEnumeration(board.game, board.human).filter { it.hostCard.name == "Lightning Bolt" }
            val entries =
                OfferDiff.classify(
                    OfferDiff.diff(forge, listOf(bolt), emptyList(), emptySet(), canExecute = { true }, accounting = accounting),
                )
            entries.filter { it.card == "Lightning Bolt" }.map { Triple(it.bucket, it.suppression, it.rule) } shouldBe
                listOf(Triple(OfferDiffBucket.ProjectionDrop, null, null))
        }

        test("a candidate the window never looked at is not playable now only when Forge rejects it for the priority player") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Mountain", human, ZoneType.Battlefield)
                    addCard("Lightning Bolt", human, ZoneType.Hand)
                }
            val candidates = PriorityActionCandidates.query(board.game, board.human)
            val bolt = candidates.forCard(board.human.hand.card("Lightning Bolt")).casts.single()
            OfferAccounting(board.human)
                .result(candidates, emptyList())
                .outcomes
                .single { it.first === bolt }
                .second shouldBe
                OfferAccounting.Outcome.Unaccounted()
        }

        test("a candidate Forge does not list and the window does not account for is unaccounted") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Mountain", human, ZoneType.Battlefield)
                    addCard("Lightning Bolt", human, ZoneType.Hand)
                }
            val candidates = PriorityActionCandidates.query(board.game, board.human)
            val accounting = OfferAccounting().result(candidates, emptyList())
            val entries = OfferDiff.classify(OfferDiff.diff(emptyList(), emptyList(), emptyList(), emptySet(), { true }, accounting))
            entries.filter { it.card == "Lightning Bolt" }.map { it.bucket to it.rule } shouldBe
                listOf(OfferDiffBucket.Unaccounted to null)
        }

        test("every hand candidate of a priority window is accounted for") {
            val board =
                startWithBoard { _, human, _ ->
                    repeat(2) { addCard("Mountain", human, ZoneType.Battlefield) }
                    addCard("Lightning Bolt", human, ZoneType.Hand)
                    addCard("Shivan Dragon", human, ZoneType.Hand)
                    addCard("Quantum Riddler", human, ZoneType.Hand)
                    addCard("Mountain", human, ZoneType.Hand)
                }
            board.offerDiff().lostPlays().shouldBeEmpty()
        }
    })

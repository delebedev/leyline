package leyline.session.costs

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.types.ForgeCardId
import leyline.game.codes.DetailKeys
import leyline.game.generator.PuzzleSource
import leyline.testkit.SessionTest
import leyline.testkit.SessionTest.Companion.HUMAN_SEAT
import leyline.testkit.SessionTest.Companion.OPPONENT_SEAT
import leyline.testkit.after
import leyline.testkit.allAnnotations
import leyline.testkit.annotationsOfType
import leyline.testkit.detailInt
import leyline.testkit.detailString
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/** Which permanents automatic payment taps for a spell's generic cost, and when floated mana pays it instead. */
class AutomaticManaPaymentTest :
    SessionTest({
        val prospectorPayments =
            listOf(
                Triple("Goblin Instigator", "", true),
                Triple("Raging Goblin", "", false),
                Triple("Goblin Instigator", ";Mountain", false),
            )
        for ((spellName, land, usesPiker) in prospectorPayments) {
            val sources = if (land.isEmpty()) "Prospector" else "Prospector and Mountain"
            session(
                "automatic payment for $spellName with $sources",
                puzzle = """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=$spellName
                    humanbattlefield=Skirk Prospector;Goblin Piker$land
                    humanlibrary=Plains
                    ailibrary=Mountain
                """,
            ) {
                val spellIid = human.hand.iid(spellName)
                val offer =
                    allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.single {
                        it.instanceId == spellIid && it.actionType == ActionType.Cast
                    }
                val payment = after { submitAction(offer) }
                payment.messages.none { it.hasIllegalRequestMessage() } shouldBe true
                passUntil(maxPasses = 5) { human.isCardInPlay(spellName) } shouldBe true
                human.graveyard.card("Skirk Prospector")
                human.isCardInPlay("Goblin Piker") shouldBe !usesPiker
                if (usesPiker) human.graveyard.card("Goblin Piker")
                if (land.isNotEmpty()) human.battlefield.card("Mountain").isTapped shouldBe true
                human.manaPool.totalMana() shouldBe 0
            }
        }

        // protocol: TappedUntappedPermanent.agrees-with-object TappedUntappedPermanent.mana-ability-affector
        session(
            "Llanowar Elves taps for its mana while Badgermole Cub adds untapped bonus mana",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Grizzly Bears
                humanbattlefield=Llanowar Elves;Badgermole Cub
                humanlibrary=Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val elvesIid = human.battlefield.iid("Llanowar Elves")
            val cubIid = human.battlefield.iid("Badgermole Cub")
            val messages =
                after {
                    castSpellByName("Grizzly Bears").shouldBeTrue()
                    passUntilResolved()
                }.messages
            val paid = messages.annotationsOfType(AnnotationType.ManaPaid)
            val taps = messages.annotationsOfType(AnnotationType.TappedUntappedPermanent)
            val elvesManaAbility =
                messages.annotationsOfType(AnnotationType.AbilityInstanceCreated).single { it.affectorId == elvesIid }
            assertSoftly {
                human.battlefield.card("Grizzly Bears")
                human.battlefield.card("Llanowar Elves").isTapped shouldBe true
                human.battlefield.card("Badgermole Cub").isTapped shouldBe false
                paid.map { it.affectorId } shouldContainExactlyInAnyOrder listOf(elvesIid, cubIid)
                paid.map { it.detailInt(DetailKeys.COLOR) } shouldBe List(2) { ManaColor.Green_afc9.number }
                paid.map { it.affectedIdsList }.distinct().size shouldBe 1
                taps.filter { cubIid in it.affectedIdsList }.shouldBeEmpty()
                taps.single { elvesIid in it.affectedIdsList }.affectorId shouldBe elvesManaAbility.affectedIdsList.single()
            }
        }

        // protocol: TappedUntappedPermanent.agrees-with-object TappedUntappedPermanent.mana-ability-affector
        session(
            "Loam Dryad taps Badgermole Cub for mana and both creatures pay for Grizzly Bears",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Grizzly Bears
                humanbattlefield=Loam Dryad;Badgermole Cub
                humanlibrary=Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val dryadIid = human.battlefield.iid("Loam Dryad")
            val cubIid = human.battlefield.iid("Badgermole Cub")
            val messages =
                after {
                    castSpellByName("Grizzly Bears").shouldBeTrue()
                    passUntilResolved()
                }.messages
            val payments = messages.annotationsOfType(AnnotationType.ManaPaid)
            val taps = messages.annotationsOfType(AnnotationType.TappedUntappedPermanent)
            val dryadAbility = messages.annotationsOfType(AnnotationType.AbilityInstanceCreated).single { it.affectorId == dryadIid }
            assertSoftly {
                human.battlefield.card("Grizzly Bears")
                human.battlefield.card("Loam Dryad").isTapped shouldBe true
                human.battlefield.card("Badgermole Cub").isTapped shouldBe true
                payments.map { it.affectorId } shouldContainExactlyInAnyOrder listOf(dryadIid, cubIid)
                taps.map { it.affectedIdsList.single() } shouldContainExactlyInAnyOrder listOf(dryadIid, cubIid)
                taps.map { it.detailInt("tapped") } shouldBe listOf(1, 1)
                taps.single { dryadIid in it.affectedIdsList }.affectorId shouldBe dryadAbility.affectedIdsList.single()
            }
        }

        session(
            "mana from The First Eruption's second chapter is spent without tapping the Saga",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Upkeep
                HumanLife=20
                AILife=20

                humanhand=Lightning Strike
                humanbattlefield=The First Eruption|Counters:LORE=1
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val sagaIid = human.battlefield.iid("The First Eruption")
            passUntil { human.manaPool.totalMana() == 2 }.shouldBeTrue()
            val messages =
                after {
                    castSpellByName("Lightning Strike").shouldBeTrue()
                    selectTargets(listOf(OPPONENT_SEAT))
                    passUntilResolved()
                }.messages
            val paid = messages.annotationsOfType(AnnotationType.ManaPaid)
            assertSoftly {
                paid.map { it.affectorId } shouldBe listOf(sagaIid, sagaIid)
                paid.map { it.detailInt(DetailKeys.COLOR) } shouldBe List(2) { ManaColor.Red_afc9.number }
                messages.annotationsOfType(AnnotationType.TappedUntappedPermanent).filter { sagaIid in it.affectedIdsList }.shouldBeEmpty()
                messages.annotationsOfType(AnnotationType.AbilityInstanceCreated).filter { it.affectorId == sagaIid }.shouldBeEmpty()
                human.battlefield.card("The First Eruption").isTapped shouldBe false
                human.manaPool.totalMana() shouldBe 0
                ai.life shouldBe 17
            }
        }

        session(
            "spending Ancient Tomb's remaining mana does not retire its next activation",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Expedition Map;Chromatic Star;Guardian Idol
                humanbattlefield=Ancient Tomb;Ley Druid
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val tombIid = human.battlefield.iid("Ancient Tomb")
            castSpellByName("Expedition Map").shouldBeTrue()
            passUntilResolved()
            human.manaPool.totalMana() shouldBe 1
            human.life shouldBe 18

            val residualSpend =
                after {
                    castSpellByName("Chromatic Star").shouldBeTrue()
                    passUntilResolved()
                }.messages
            assertSoftly {
                residualSpend.annotationsOfType(AnnotationType.ManaPaid).single().affectorId shouldBe tombIid
                residualSpend.annotationsOfType(AnnotationType.AbilityInstanceCreated).filter { it.affectorId == tombIid }.shouldBeEmpty()
                human.manaPool.totalMana() shouldBe 0
                human.life shouldBe 18
            }

            activateAbility("Ley Druid").shouldBeTrue()
            selectTargets(listOf(tombIid))
            check(passUntil(maxPasses = 5) { !human.battlefield.card("Ancient Tomb").isTapped }) {
                "Ley Druid did not untap Ancient Tomb"
            }
            val reactivation =
                after {
                    castSpellByName("Guardian Idol").shouldBeTrue()
                    passUntilResolved()
                }.messages
            val created = reactivation.annotationsOfType(AnnotationType.AbilityInstanceCreated).single { it.affectorId == tombIid }
            val deleted = reactivation.annotationsOfType(AnnotationType.AbilityInstanceDeleted).single { it.affectorId == tombIid }
            assertSoftly {
                reactivation.annotationsOfType(AnnotationType.ManaPaid).map { it.affectorId } shouldBe listOf(tombIid, tombIid)
                deleted.affectedIdsList shouldBe created.affectedIdsList
                human.battlefield.card("Ancient Tomb").isTapped shouldBe true
                human.life shouldBe 16
            }
        }

        val requiredTomb = PuzzleSource.definitionFromResource("data/puzzles/required-multi-mana-generic-payment.pzl").content

        session(
            "a required two-mana land pays a generic cost with one other land and no floating mana",
            puzzle = requiredTomb,
            fullControl = true,
        ) {
            castSpellByName("Dragon's Hoard").shouldBeTrue()
            passUntilResolved()

            assertSoftly {
                human.battlefield.card("Dragon's Hoard")
                human.battlefield.card("Ancient Tomb").isTapped shouldBe true
                human.getZone(ZoneType.Battlefield).cards.count { it.isLand && it.isTapped } shouldBe 2
                human.manaPool.totalMana() shouldBe 0
                human.life shouldBe 18
            }
        }

        session(
            "a required two-mana land keeps the only source of a colour a held card needs",
            puzzle = requiredTomb.replace("humanhand=Dragon's Hoard", "humanhand=Dragon's Hoard;Shock"),
            fullControl = true,
        ) {
            castSpellByName("Dragon's Hoard").shouldBeTrue()
            passUntilResolved()

            assertSoftly {
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { it.isTapped }
                    .map { it.name } shouldContainExactlyInAnyOrder listOf("Terrain Generator", "Ancient Tomb")
                human.manaPool.totalMana() shouldBe 0
            }
        }

        session(
            "one activation of a three-mana chosen-colour source pays a two-mana spell",
            puzzle = PuzzleSource.definitionFromResource("data/puzzles/chosen-color-multi-mana-payment.pzl").content,
            fullControl = true,
        ) {
            val strike =
                accumulator.actions!!.actionsList.single {
                    it.actionType == ActionType.Cast && it.instanceId == human.hand.iid("Lightning Strike")
                }
            strike.autoTapSolution.autoTapActionsList
                .single()
                .instanceId shouldBe human.battlefield.iid("Gilded Lotus")
            castSpellByName("Lightning Strike").shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))
            passUntil { isGameOver() }.shouldBeTrue()

            assertSoftly {
                human.hasWon().shouldBeTrue()
                human.battlefield.card("Gilded Lotus").isTapped shouldBe true
            }
        }

        // Foundry Inspector makes Hedron Archive cost {3}; Azorius Signet needs {1} from another source before it can add {W}{U}.
        val inertMox = PuzzleSource.definitionFromResource("data/puzzles/inert-reflected-mana-signet-payment.pzl").content

        session(
            "mana the player floated first pays a cost beside a source that can produce nothing",
            puzzle = inertMox,
            fullControl = true,
        ) {
            check(activateMana("Raffine's Tower")) { "Raffine's Tower has no mana activation offered" }
            check(activateMana("Azorius Signet")) { "Azorius Signet has no mana activation offered" }
            check(activateMana("Talisman of Hierarchy")) { "Talisman of Hierarchy has no mana activation offered" }
            check(castSpellByName("Hedron Archive")) { "Hedron Archive is not in hand" }
            passUntilResolved()

            assertSoftly {
                human.battlefield.card("Hedron Archive")
                human.battlefield.card("Mox Amber").isTapped shouldBe false
                human.manaPool.totalMana() shouldBe 0
            }
        }

        session(
            "a mana source that can produce nothing does not stop automatic payment",
            puzzle = inertMox,
            fullControl = true,
        ) {
            castSpellByName("Hedron Archive").shouldBeTrue()
            passUntilResolved()

            assertSoftly {
                human.battlefield.card("Hedron Archive")
                human.battlefield.card("Mox Amber").isTapped shouldBe false
                human.manaPool.totalMana() shouldBe 0
            }
        }

        val sculptingSteel = PuzzleSource.definitionFromResource("data/puzzles/sculpting-steel-copy.pzl").content

        session("a commander-colour source with no commander is not tapped", puzzle = sculptingSteel) {
            castSpellByName("Sculpting Steel").shouldBeTrue()

            assertSoftly {
                human.battlefield.card("Arcane Signet").isTapped shouldBe false
                human.manaPool.totalMana() shouldBe 0
            }
        }

        // protocol: Activate_Mana.bracket
        session("floated mana is reported when it is made and pays with ManaPaid only", puzzle = sculptingSteel) {
            val solRingIid = human.battlefield.iid("Sol Ring")
            val offeredGrpId =
                accumulator.actions!!
                    .actionsList
                    .first { it.actionType == ActionType.ActivateMana && it.instanceId == solRingIid }
                    .abilityGrpId
            val floatMessages = after { activateMana("Sol Ring").shouldBeTrue() }.messages
            val castMessages = after { castSpellByName("Sculpting Steel").shouldBeTrue() }.messages
            val bracket =
                listOf(
                    AnnotationType.AbilityInstanceCreated,
                    AnnotationType.TappedUntappedPermanent,
                    AnnotationType.UserActionTaken,
                    AnnotationType.AbilityInstanceDeleted,
                )
            val floatRows =
                floatMessages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.annotationsList }
                    .filter { it.typeList.first() in bracket }

            assertSoftly {
                floatRows.map { it.typeList.first() } shouldBe bracket
                floatRows.first().affectorId shouldBe solRingIid
                floatRows[1].affectedIdsList shouldBe listOf(solRingIid)
                offeredGrpId shouldNotBe 0
                floatRows[2].detailInt(DetailKeys.ABILITY_GRP_ID) shouldBe offeredGrpId
                castMessages.annotationsOfType(AnnotationType.ManaPaid).count { it.affectorId == solRingIid } shouldBe 2
                castMessages.annotationsOfType(AnnotationType.AbilityInstanceCreated).count { it.affectorId == solRingIid } shouldBe 0
                castMessages.annotationsOfType(AnnotationType.TappedUntappedPermanent).count { solRingIid in it.affectedIdsList } shouldBe 0
                human.battlefield.card("Arcane Signet").isTapped shouldBe false
                human.manaPool.totalMana() shouldBe 0
            }
        }

        session(
            "mana tapped before an additional cost's prompt is reported with the spell",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Tormenting Voice;Plains;Plains
                humanbattlefield=Mountain;Mountain;Mountain;Mountain
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val messages =
                after {
                    castSpellByName("Tormenting Voice").shouldBeTrue()
                    val discard = allMessages.last { it.hasSelectNReq() }.selectNReq
                    respondToSelectN(listOf(discard.idsList.first()))
                }.messages
            val tapped =
                human
                    .getZone(
                        ZoneType.Battlefield,
                    ).cards
                    .filter { it.isTapped }
                    .map { bridge.getOrAllocInstanceId(ForgeCardId(it.id)).value }

            assertSoftly {
                tapped.size shouldBe 2
                messages.annotationsOfType(AnnotationType.AbilityInstanceCreated).map { it.affectorId } shouldContainAll tapped
                messages
                    .annotationsOfType(AnnotationType.UserActionTaken)
                    .count { it.detailInt(DetailKeys.ACTION_TYPE) == ActionType.ActivateMana.number } shouldBe 2
                messages.annotationsOfType(AnnotationType.ManaPaid).map { it.affectorId } shouldContainAll tapped
            }
        }

        // protocol: ManaPaid.single-consumer ManaPaid.source-affector
        // protocol: UserActionTaken.activate-mana TappedUntappedPermanent.mana-ability-affector
        session(
            "Treasure activation precedes discard and its mana pays for Tormenting Voice",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Tormenting Voice;Plains;Plains
                humanbattlefield=T:c_a_treasure_sac;T:c_a_treasure_sac
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            fullControl = true,
        ) {
            val sources = human.getZone(ZoneType.Battlefield).cards.map { human.battlefield.iid(it) }
            sources.size shouldBe 2
            val offered = accumulator.actions!!.actionsList.single { it.actionType == ActionType.Cast }
            val offeredProducers = offered.autoTapSolution.autoTapActionsList.associate { it.instanceId to it.abilityGrpId }
            offeredProducers.keys shouldContainExactlyInAnyOrder sources

            val before = after { castSpellByName("Tormenting Voice").shouldBeTrue() }.messages
            val discard = before.single { it.hasSelectNReq() }.selectNReq
            val after = after { respondToSelectN(listOf(discard.idsList.first())) }.messages
            val rows = before.allAnnotations()
            val created = before.annotationsOfType(AnnotationType.AbilityInstanceCreated)
            val tapped = before.annotationsOfType(AnnotationType.TappedUntappedPermanent)
            val activated =
                before
                    .annotationsOfType(AnnotationType.UserActionTaken)
                    .filter { it.detailInt(DetailKeys.ACTION_TYPE) == ActionType.ActivateMana.number }
            val deleted = before.annotationsOfType(AnnotationType.AbilityInstanceDeleted)
            val sacrifices =
                before
                    .annotationsOfType(AnnotationType.ZoneTransfer_af5a)
                    .filter { it.detailString("category") == "Sacrifice" }
            val cast =
                after
                    .annotationsOfType(AnnotationType.UserActionTaken)
                    .single { it.detailInt(DetailKeys.ACTION_TYPE) == ActionType.Cast.number }
            val stackTransfer =
                (before + after)
                    .annotationsOfType(AnnotationType.ZoneTransfer_af5a)
                    .single { it.detailString("category") == "CastSpell" }
            val payments = after.annotationsOfType(AnnotationType.ManaPaid)
            val tokenDeletions = before.annotationsOfType(AnnotationType.TokenDeleted)

            passUntilResolved()
            assertSoftly {
                created.map { it.affectorId } shouldContainExactlyInAnyOrder sources
                tapped.flatMap { it.affectedIdsList } shouldContainExactlyInAnyOrder sources
                activated.map { it.affectedIdsList } shouldContainExactlyInAnyOrder created.map { it.affectedIdsList }
                deleted.map { it.affectorId } shouldContainExactlyInAnyOrder sources
                deleted.map { it.affectedIdsList } shouldContainExactlyInAnyOrder created.map { it.affectedIdsList }
                sacrifices.size shouldBe 2
                tokenDeletions.map { it.affectedIdsList } shouldContainExactlyInAnyOrder sacrifices.map { it.affectedIdsList }
                before.annotationsOfType(AnnotationType.ManaPaid).shouldBeEmpty()
                after.annotationsOfType(AnnotationType.TokenDeleted).shouldBeEmpty()
                after.annotationsOfType(AnnotationType.AbilityInstanceCreated).shouldBeEmpty()
                after.annotationsOfType(AnnotationType.TappedUntappedPermanent).shouldBeEmpty()
                after.annotationsOfType(AnnotationType.AbilityInstanceDeleted).shouldBeEmpty()
                after
                    .annotationsOfType(AnnotationType.UserActionTaken)
                    .filter { it.detailInt(DetailKeys.ACTION_TYPE) == ActionType.ActivateMana.number }
                    .shouldBeEmpty()
                payments.map { it.affectorId } shouldContainExactlyInAnyOrder sources
                cast.affectedIdsList shouldBe stackTransfer.affectedIdsList
                payments.map { it.affectedIdsList } shouldBe List(2) { stackTransfer.affectedIdsList }
                human.getZone(ZoneType.Battlefield).cards.shouldBeEmpty()
                human.getZone(ZoneType.Hand).cards.size shouldBe 3
                human
                    .getZone(ZoneType.Graveyard)
                    .cards
                    .map { it.name }
                    .sorted() shouldBe listOf("Plains", "Tormenting Voice")
            }

            for (creation in created) {
                val ability = creation.affectedIdsList
                val tap = tapped.single { it.affectorId == ability.single() }
                val activation = activated.single { it.affectedIdsList == ability }
                val grpId = activation.detailInt(DetailKeys.ABILITY_GRP_ID)
                val reallocation =
                    rows.single {
                        AnnotationType.ObjectIdChanged in it.typeList && it.detailInt("orig_id") == creation.affectorId
                    }
                val transfer = sacrifices.single { it.affectedIdsList == listOf(reallocation.detailInt("new_id")) }
                val deletion = deleted.single { it.affectedIdsList == ability }
                val tokenDeletion = tokenDeletions.single { it.affectedIdsList == transfer.affectedIdsList }
                val departedIds = listOf(creation.affectorId, reallocation.detailInt("new_id"))

                assertSoftly {
                    grpId shouldNotBe 0
                    grpId shouldBe offeredProducers.getValue(creation.affectorId)
                    rows.indexOf(creation) shouldBeLessThan rows.indexOf(tap)
                    rows.indexOf(tap) shouldBeLessThan rows.indexOf(activation)
                    rows.indexOf(activation) shouldBeLessThan rows.indexOf(reallocation)
                    rows.indexOf(reallocation) shouldBeLessThan rows.indexOf(transfer)
                    rows.indexOf(transfer) shouldBeLessThan rows.indexOf(deletion)
                    rows.indexOf(activation) shouldBeLessThan rows.indexOf(tokenDeletion)
                    after
                        .filter { it.hasGameStateMessage() }
                        .flatMap { it.gameStateMessage.gameObjectsList }
                        .filter { it.instanceId in departedIds }
                        .shouldBeEmpty()
                }
            }
        }

        session(
            "cancelled discard leaves sacrificed mana available for another spell without another activation",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Tormenting Voice;Mind Stone;Plains
                humanbattlefield=T:c_a_treasure_sac;T:c_a_treasure_sac
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            fullControl = true,
        ) {
            val sources = human.getZone(ZoneType.Battlefield).cards.map { human.battlefield.iid(it) }
            val before = after { castSpellByName("Tormenting Voice").shouldBeTrue() }.messages
            before.annotationsOfType(AnnotationType.AbilityInstanceCreated).map { it.affectorId } shouldContainExactlyInAnyOrder sources
            before.single { it.hasSelectNReq() }.selectNReq.minSel shouldBe 0
            val cancelled =
                after {
                    respondToSelectN(emptyList())
                    awaitDeliveredStop()
                }.messages
            assertSoftly {
                cancelled.annotationsOfType(AnnotationType.ManaPaid).shouldBeEmpty()
                cancelled.annotationsOfType(AnnotationType.AbilityInstanceDeleted).shouldBeEmpty()
                human.getZone(ZoneType.Graveyard).cards.shouldBeEmpty()
                human.hand.card("Tormenting Voice")
                human.manaPool.totalMana() shouldBe 2
                cancelled
                    .gameStateMessages()
                    .flatMap { it.playersList }
                    .last { it.systemSeatNumber == HUMAN_SEAT }
                    .manaPoolList
                    .flatMap { mana -> List(mana.count) { mana.srcInstanceId } } shouldContainExactlyInAnyOrder sources
            }

            val retry =
                after {
                    castSpellByName("Mind Stone").shouldBeTrue()
                    passUntilResolved()
                }.messages
            val cast =
                retry
                    .annotationsOfType(AnnotationType.UserActionTaken)
                    .single { it.detailInt(DetailKeys.ACTION_TYPE) == ActionType.Cast.number }
            val payments = retry.annotationsOfType(AnnotationType.ManaPaid)
            assertSoftly {
                payments.map { it.affectorId } shouldContainExactlyInAnyOrder sources
                payments.map { it.affectedIdsList } shouldBe List(2) { cast.affectedIdsList }
                retry.annotationsOfType(AnnotationType.AbilityInstanceCreated).shouldBeEmpty()
                retry.annotationsOfType(AnnotationType.AbilityInstanceDeleted).shouldBeEmpty()
                retry.annotationsOfType(AnnotationType.TappedUntappedPermanent).shouldBeEmpty()
                human.battlefield.card("Mind Stone")
                human.manaPool.totalMana() shouldBe 0
            }
        }

        session(
            "floated mana names the ability that made it, not one used earlier",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Sol Ring
                humanbattlefield=Shivan Reef;Ley Druid
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            fullControl = true,
        ) {
            val reefIid = human.battlefield.iid("Shivan Reef")
            val offers = {
                accumulator.actions!!.actionsList.filter { it.actionType == ActionType.ActivateMana && it.instanceId == reefIid }
            }
            val isRed = { action: Action -> action.manaPaymentOptionsList.any { o -> o.manaList.any { it.color == ManaColor.Red_afc9 } } }
            val redOffer = offers().single(isRed)
            val redIndex = offers().indexOf(redOffer)
            // Reef's {C} ability pays for Sol Ring, then Ley Druid untaps the Reef.
            castSpellByName("Sol Ring").shouldBeTrue()
            passUntilResolved()
            assertSoftly {
                human.battlefield.card("Shivan Reef").isTapped shouldBe true
                human.life shouldBe 20
            }
            check(activateAbility("Ley Druid"))
            check(passUntil(maxPasses = 5) { allMessages.any { it.hasSelectTargetsReq() } })
            selectTargets(listOf(reefIid))
            check(passUntil(maxPasses = 5) { !human.battlefield.card("Shivan Reef").isTapped }) { "Ley Druid did not untap the Reef" }

            val floatMessages =
                after {
                    activateMana(
                        "Shivan Reef",
                        redIndex,
                        ManaColor.Red_afc9,
                    ).shouldBeTrue()
                }.messages
            val uat =
                floatMessages
                    .annotationsOfType(AnnotationType.UserActionTaken)
                    .single { it.detailInt(DetailKeys.ACTION_TYPE) == ActionType.ActivateMana.number }

            assertSoftly {
                redOffer.abilityGrpId shouldNotBe 0
                uat.detailInt(DetailKeys.ABILITY_GRP_ID) shouldBe redOffer.abilityGrpId
            }
        }

        session(
            "floated mana names an ability whose mana comes from a sub-ability",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Nyx Lotus|Untapped;Walking Corpse;Vampire Nighthawk
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            fullControl = true,
        ) {
            val lotusIid = human.battlefield.iid("Nyx Lotus")
            val offer =
                accumulator.actions!!
                    .actionsList
                    .single { it.actionType == ActionType.ActivateMana && it.instanceId == lotusIid }
            val floatMessages =
                after {
                    check(activateMana("Nyx Lotus"))
                    respondToSelectN(listOf(3))
                }.messages
            val uat =
                floatMessages
                    .annotationsOfType(AnnotationType.UserActionTaken)
                    .single { it.detailInt(DetailKeys.ACTION_TYPE) == ActionType.ActivateMana.number }

            assertSoftly {
                human.manaPool.totalMana() shouldBe 3
                offer.abilityGrpId shouldNotBe 0
                uat.detailInt(DetailKeys.ABILITY_GRP_ID) shouldBe offer.abilityGrpId
            }
        }
    })

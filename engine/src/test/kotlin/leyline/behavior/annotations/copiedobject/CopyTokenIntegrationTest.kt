package leyline.behavior.annotations.copiedobject

import forge.card.MagicColor
import forge.game.phase.PhaseType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.bootstrap.GameBootstrap
import leyline.game.codes.DetailKeys
import leyline.game.event.FrameEventLog
import leyline.game.snapshot.GsmSnapshot
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import leyline.testkit.allPersistentAnnotations
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CardColor
import wotc.mtgo.gre.external.messaging.Messages.SubType
import leyline.testkit.StateMapperShell as StateMapper

/**
 * Integration tests for the token identity subsystem:
 * - Copy token gets source grpId + isCopy flag
 * - Copy token fields survive diff GSMs
 * - TemporaryPermanent pAnn emitted for EOT-sacrifice copies
 * - TemporaryPermanent NOT emitted for permanent copies
 *
 * Board A: Electroduplicate (copy + haste + EOT sacrifice).
 * Board B: Homunculus Horde (permanent copy via draw trigger).
 */
@Suppress("MissingAssertSoftly") // Later lifecycle steps require successful activation and resolution.
class CopyTokenIntegrationTest :
    SessionTest({

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
            TestCardRegistry.ensureCardRegistered("Electroduplicate")
            TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            TestCardRegistry.ensureCardRegistered("Mountain")
            TestCardRegistry.ensureCardRegistered("Homunculus Horde")
            TestCardRegistry.ensureCardRegistered("Quick Study")
            TestCardRegistry.ensureCardRegistered("Island")
            TestCardRegistry.ensureCardRegistered("Sage of the Skies")
            TestCardRegistry.ensureCardRegistered("Ornithopter")
            TestCardRegistry.ensureCardRegistered("Geological Appraiser")
        }

        session(
            "Eternalize pays and exiles its source before creating a functional modified copy",
            fullControl = true,
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humangraveyard=Fanatic of Rhonas
                humanbattlefield=Forest;Forest;Forest;Forest
                humanlibrary=Forest;Forest;Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                """.trimIndent(),
            turns = 5,
        ) {
            val source = human.graveyard.card("Fanatic of Rhonas")
            val sourceIid = human.graveyard.iid(source)
            val offer =
                allMessages
                    .asReversed()
                    .first { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single {
                        it.actionType == ActionType.Activate_add3 &&
                            it.instanceId == sourceIid
                    }
            offer.abilityGrpId shouldBeGreaterThan 0
            activateAbilityFromGraveyard("Fanatic of Rhonas").shouldBeTrue()
            assertSoftly {
                human.exile.card("Fanatic of Rhonas").id shouldBe source.id
                human.getZone(ZoneType.Graveyard).cards.size shouldBe 0
                human.getZone(ZoneType.Battlefield).cards.count { it.isToken } shouldBe 0
                human.getZone(ZoneType.Battlefield).cards.count { it.isLand && it.isTapped } shouldBe 4
                game().stack.size() shouldBe 1
            }
            passUntil(maxPasses = 10) { human.getZone(ZoneType.Battlefield).cards.any { it.isToken } }.shouldBeTrue()
            val token = human.battlefield.card("Fanatic of Rhonas")
            assertSoftly {
                token.isToken shouldBe true
                token.copiedPermanent.shouldNotBeNull()
                token.basePower shouldBe 4
                token.baseToughness shouldBe 4
                token.color.color shouldBe MagicColor.BLACK
                token.type.hasSubtype("Zombie") shouldBe true
                token.type.hasSubtype("Snake") shouldBe true
                token.type.hasSubtype("Druid") shouldBe true
                token.manaCost.isNoCost shouldBe true
                token.manaAbilities.size shouldBe 2
                token.hasSickness() shouldBe true
            }
            val creationTurn = turn()
            passUntil(maxPasses = 60) {
                turn() > creationTurn &&
                    game().phaseHandler.playerTurn == human &&
                    game().phaseHandler.phase == PhaseType.MAIN1
            }.shouldBeTrue()
            val manaBefore = human.manaPool.totalMana()
            val greenBefore = human.manaPool.getAmountOfColor(MagicColor.GREEN)
            activateMana("Fanatic of Rhonas", abilityIndex = 1).shouldBeTrue()
            assertSoftly {
                token.isTapped shouldBe true
                human.manaPool.totalMana() shouldBe manaBefore + 4
                human.manaPool.getAmountOfColor(MagicColor.GREEN) shouldBe greenBefore + 4
            }
        }

        session(
            "an embalmed token that chooses what to copy as it enters is created new, not renamed from the prompt's object",
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humangraveyard=Vizier of Many Faces
                humanbattlefield=Island;Island;Island;Island;Island;Grizzly Bears;Hill Giant
                humanlibrary=Island;Island;Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            holdNextOptionalAction()
            activateAbilityFromGraveyard("Vizier of Many Faces").shouldBeTrue()
            passUntil(maxPasses = 10) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            val promptObjectIid = allMessages.last { it.hasOptionalActionMessage() }.optionalActionMessage.sourceId
            respondToOptionalAction(accept = true)
            val bears = human.battlefield.iid("Grizzly Bears")
            lastSelectNReq().idsList shouldContain bears
            respondToSelectN(listOf(bears))
            passUntil(maxPasses = 10) { human.getZone(ZoneType.Battlefield).cards.any { it.isToken } }.shouldBeTrue()
            val token = human.getZone(ZoneType.Battlefield).cards.single { it.isToken }
            val tokenIid = human.battlefield.iid(token)
            val annotations =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.annotationsList }
            // protocol: ObjectIdChanged.orig-not-ended
            assertSoftly {
                token.name shouldBe "Grizzly Bears"
                tokenIid shouldNotBe promptObjectIid
                annotations.filter { AnnotationType.TokenCreated in it.typeList }.flatMap { it.affectedIdsList } shouldContain tokenIid
                annotations
                    .filter { AnnotationType.ObjectIdChanged in it.typeList }
                    .map { it.detailInt(DetailKeys.ORIG_ID) } shouldNotContain promptObjectIid
            }

            // The token is the chosen creature plus embalm's changes, not the embalmed card.
            val bearsGrpId = bridge.cardRepository.findGrpIdByName("Grizzly Bears")!!
            val shown =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.gameObjectsList }
                    .last { it.instanceId == tokenIid }
            assertSoftly {
                shown.grpId shouldBe bearsGrpId
                shown.overlayGrpId shouldBe bearsGrpId
                shown.subtypesList shouldContain SubType.Bear
                shown.subtypesList shouldContain SubType.Zombie
                shown.subtypesList shouldNotContain SubType.Shapeshifter
                shown.colorList shouldBe listOf(CardColor.White_a3b0)
                shown.uniqueAbilitiesList.map { it.grpId } shouldBe emptyList()
                allMessages.allPersistentAnnotations().none { AnnotationType.CopiedObject in it.typeList } shouldBe true
            }
        }

        session(
            "Phantasmal Image keeps its printed definition and publishes the copy exception with the overlay",
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Phantasmal Image
                humanbattlefield=Island;Island;Grizzly Bears
                humanlibrary=Island;Island;Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val original = accumulator.objects.getValue(human.hand.iid("Phantasmal Image")).grpId
            holdNextOptionalAction()
            castSpellByName("Phantasmal Image").shouldBeTrue()
            passUntil(maxPasses = 10) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            respondToOptionalAction(accept = true)
            passUntil(maxPasses = 10) { human.getZone(ZoneType.Battlefield).cards.count { it.name == "Grizzly Bears" } == 2 }.shouldBeTrue()
            val image = human.getZone(ZoneType.Battlefield).cards.single { it.name == "Grizzly Bears" && it.isCloned }
            val imageIid = human.battlefield.iid(image)
            val bearsGrpId = bridge.cardRepository.findGrpIdByName("Grizzly Bears")!!
            val shown =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.gameObjectsList }
                    .last { it.instanceId == imageIid }
            assertSoftly {
                shown.grpId shouldBe original
                shown.overlayGrpId shouldBe bearsGrpId
                shown.subtypesList shouldContain SubType.Bear
                shown.subtypesList shouldContain SubType.Illusion
                allMessages
                    .allPersistentAnnotations()
                    .single { AnnotationType.CopiedObject in it.typeList && imageIid in it.affectedIdsList }
                    .detailInt(DetailKeys.COPY_FROM_GRPID) shouldBe bearsGrpId
            }
        }

        session(
            "a clone that keeps its own name still takes the copied creature's color",
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Superior Spider-Man
                humangraveyard=Grizzly Bears
                humanbattlefield=Island;Island;Swamp;Swamp
                humanlibrary=Island;Island;Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            holdNextOptionalAction()
            castSpellByName("Superior Spider-Man").shouldBeTrue()
            passUntil { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            respondToOptionalAction(accept = true)
            passUntilResolved()
            val clone = human.battlefield.card("Superior Spider-Man")
            clone.isCloned.shouldBeTrue()
            clone.color.hasGreen().shouldBeTrue()
            accumulator.objects.getValue(human.battlefield.iid(clone)).colorList shouldBe listOf(CardColor.Green_a3b0)
        }

        fun MatchFlowHarness.assertCopiedPermanentLifetime() {
            human.getZone(ZoneType.Battlefield).cards.count { it.name == "Sage of the Skies" } shouldBe 2
            val copy = human.getZone(ZoneType.Battlefield).cards.single { it.isToken }
            val copyIid = human.battlefield.iid(copy)
            playLand("Forest").shouldBeTrue()
            val states = allMessages.filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
            val entered =
                states.indexOfFirst { state ->
                    state.gameObjectsList.any { it.instanceId == copyIid && it.type.name == "Token" }
                }
            entered shouldBeGreaterThan -1
            states.drop(entered).flatMap { it.diffDeletedInstanceIdsList }.filter { it == copyIid } shouldBe emptyList()
            states.forEach { state ->
                state.gameObjectsList
                    .map { it.instanceId }
                    .distinct()
                    .size shouldBe state.gameObjectsCount
            }
            assertSoftly {
                allMessages.allPersistentAnnotations().none { AnnotationType.CopiedObject in it.typeList } shouldBe true
                human.getZone(ZoneType.Battlefield).cards.count { it.name == "Sage of the Skies" } shouldBe 2
            }
        }

        session(
            "a copied permanent spell retains its battlefield identity after both spells resolve",
            fullControl = true,
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Ornithopter;Sage of the Skies;Forest
                humanbattlefield=Plains;Plains;Plains
                humanlibrary=Plains;Plains;Plains;Plains;Plains
                ailibrary=Forest;Forest;Forest;Forest;Forest
                """.trimIndent(),
        ) {
            castSpellByName("Ornithopter").shouldBeTrue()
            passUntilResolved()
            castSpellByName("Sage of the Skies").shouldBeTrue()
            passUntilResolved()
            assertCopiedPermanentLifetime()
        }

        session(
            "Discover preserves a copied permanent through later diffs",
            fullControl = true,
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Geological Appraiser;Forest
                humanbattlefield=Mountain;Mountain;Mountain;Mountain
                humanlibrary=Sage of the Skies;Mountain;Mountain;Mountain;Mountain;Mountain
                ailibrary=Forest;Forest;Forest;Forest;Forest
                """.trimIndent(),
        ) {
            castSpellByName("Geological Appraiser").shouldBeTrue()
            passUntil(maxPasses = 10) {
                allMessages.lastOrNull { it.hasActionsAvailableReq() }?.actionsAvailableReq?.actionsList?.any {
                    it.actionType == ActionType.Cast && it.grpId == bridge.cardRepository.findGrpIdByName("Sage of the Skies")
                } == true
            }.shouldBeTrue()
            val offeredCast =
                allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.single {
                    it.actionType == ActionType.Cast
                }
            submitAction(offeredCast)
            passUntilResolved()
            assertCopiedPermanentLifetime()
        }

        // Board A: Electroduplicate targeting Grizzly Bears
        // Produces a copy token with haste + EOT sacrifice
        val puzzleText =
            """
            [metadata]
            Name:Copy Token Test
            Goal:Win
            Turns:5
            Difficulty:Easy
            Description:Cast Electroduplicate to create a copy of Grizzly Bears.

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Electroduplicate
            humanbattlefield=Grizzly Bears;Mountain;Mountain;Mountain
            humanlibrary=Mountain;Mountain;Mountain;Mountain;Mountain
            aibattlefield=Mountain
            ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
            """.trimIndent()

        /**
         * Cast Electroduplicate, resolve, and return the copy token's Forge Card
         * plus its instanceId.
         */
        fun MatchFlowHarness.castAndResolveCopy(): Pair<forge.game.card.Card, Int> {
            // Preconditions
            human
                .getZone(ZoneType.Hand)
                .cards
                .any { it.name == "Electroduplicate" }
                .shouldBeTrue()
            val creatures = humanBattlefieldCreatures()
            creatures.shouldNotBeEmpty()
            val bearsIid = creatures.first { it.second == "Grizzly Bears" }.first

            // Cast Electroduplicate targeting Grizzly Bears
            castSpellByName("Electroduplicate").shouldBeTrue()
            selectTargets(listOf(bearsIid))

            // Pass priority until copy token appears
            repeat(10) {
                val tokens = human.getZone(ZoneType.Battlefield).cards.filter { it.isToken }
                if (tokens.isNotEmpty()) return@repeat
                passPriority()
            }

            val copyToken =
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .firstOrNull { it.isToken }
                    .shouldNotBeNull()
            val copyIid = human.battlefield.iid(copyToken)

            return copyToken to copyIid
        }

        session("copy token gets source grpId, isCopy, and objectSourceGrpId", puzzle = puzzleText) {
            val (copyToken, copyIid) = castAndResolveCopy()

            // Forge should mark this as a copy
            copyToken.copiedPermanent.shouldNotBeNull()
            copyToken.isToken.shouldBeTrue()

            // Build GSM and find the copy token object
            val snapCopy1 = GsmSnapshot.capture(game(), bridge, "test-copy", 1)
            val gsm =
                StateMapper
                    .buildFromSnapshot(
                        snapCopy1,
                        1,
                        "test-copy",
                        bridge,
                        viewingSeatId = 1,
                        effectFacts = bridge.materializeEffectProjectionFacts(),
                        abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
                    ).gsm
            val copyObj =
                gsm.gameObjectsList
                    .firstOrNull { it.instanceId == copyIid }
                    .shouldNotBeNull()

            // Source grpId — should match Grizzly Bears, not a token grpId
            val bearsGrpId = bridge.cardRepository.findGrpIdByName("Grizzly Bears")!!
            assertSoftly {
                copyObj.grpId shouldBe bearsGrpId
                copyObj.overlayGrpId shouldBe bearsGrpId
                copyObj.objectSourceGrpId shouldBe bearsGrpId
                copyObj.isCopy shouldBe true
            }
        }

        session("copy token retains cardTypes and power/toughness in GSM", puzzle = puzzleText) {
            val (_, copyIid) = castAndResolveCopy()

            val snapCopy2 = GsmSnapshot.capture(game(), bridge, "test-copy", 1)
            val gsm =
                StateMapper
                    .buildFromSnapshot(
                        snapCopy2,
                        1,
                        "test-copy",
                        bridge,
                        viewingSeatId = 1,
                        effectFacts = bridge.materializeEffectProjectionFacts(),
                        abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
                    ).gsm
            val copyObj = gsm.gameObjectsList.first { it.instanceId == copyIid }

            assertSoftly {
                copyObj.cardTypesList.shouldNotBeEmpty()
                copyObj.cardTypesList shouldContain wotc.mtgo.gre.external.messaging.Messages.CardType.Creature
                copyObj.power.value shouldBe 2
                copyObj.toughness.value shouldBe 2
            }
        }

        session(
            "copy token fields survive diff GSM",
            fullControl = true,
            puzzle = puzzleText,
        ) {
            val (_, copyIid) = castAndResolveCopy()

            // First GSM — establishes baseline (apply mutations so recordZone fires)
            val snapCopy3 = GsmSnapshot.capture(game(), bridge, "test-copy", 1)
            val baselineResult =
                StateMapper.buildFromSnapshot(
                    snapCopy3,
                    1,
                    "test-copy",
                    bridge,
                    viewingSeatId = 1,
                    effectFacts = bridge.materializeEffectProjectionFacts(),
                    abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
                )
            bridge.commitProjection(baselineResult.transition)

            // Trigger a state change (pass priority) so a diff is generated
            passPriority()

            // Second GSM — diff from baseline
            val snapCopy4 = GsmSnapshot.capture(game(), bridge, "test-copy", 2)
            val gsm2 =
                StateMapper
                    .buildDiff(
                        snapCopy3,
                        snapCopy4,
                        FrameEventLog.EMPTY,
                        2,
                        "test-copy",
                        bridge,
                        viewingSeatId = 1,
                        effectFacts = bridge.materializeEffectProjectionFacts(),
                        abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
                    ).gsm

            // If the copy token appears in the diff, its fields must be intact
            val copyInDiff = gsm2.gameObjectsList.firstOrNull { it.instanceId == copyIid }
            if (copyInDiff != null) {
                val bearsGrpId = bridge.cardRepository.findGrpIdByName("Grizzly Bears")!!
                assertSoftly {
                    copyInDiff.grpId shouldBe bearsGrpId
                    copyInDiff.isCopy shouldBe true
                    copyInDiff.cardTypesList.shouldNotBeEmpty()
                }
            }
            // If absent from diff, it means unchanged — equally valid (no field stripping)

            // Registry should have cached the grpId
            bridge.tokenRegistry
                .resolve(copyIid)
                .shouldNotBeNull()
        }

        session("TemporaryPermanent pAnn emitted for EOT-sacrifice copy", puzzle = puzzleText) {
            val (copyToken, copyIid) = castAndResolveCopy()

            // Electroduplicate adds EndOfTurnLeavePlay SVar
            copyToken.hasSVar("EndOfTurnLeavePlay").shouldBeTrue()

            // Build GSM — should have TemporaryPermanent persistent annotation
            val snapCopy4 = GsmSnapshot.capture(game(), bridge, "test-copy", 1)
            val gsm =
                StateMapper
                    .buildFromSnapshot(
                        snapCopy4,
                        1,
                        "test-copy",
                        bridge,
                        viewingSeatId = 1,
                        effectFacts = bridge.materializeEffectProjectionFacts(),
                        abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
                    ).gsm
            val tempPerm =
                gsm.persistentAnnotationsList
                    .firstOrNull { ann ->
                        ann.typeList.contains(AnnotationType.TemporaryPermanent) &&
                            ann.affectorId == copyIid
                    }.shouldNotBeNull()

            tempPerm.affectedIdsList shouldContain copyIid
            tempPerm.detailInt(DetailKeys.ABILITY_GRP_ID_UPPER) shouldBe 192424
        }

        // --- Board B: Homunculus Horde (permanent copy, no EOT sacrifice) ---

        // Quick Study draws 2 cards — guarantees both draws happen from one spell,
        // firing the "second card drawn" trigger regardless of draw-step state.
        val homunculusPuzzle =
            """
            [metadata]
            Name:Homunculus Horde Copy
            Goal:Win
            Turns:5
            Difficulty:Easy
            Description:Cast Quick Study to trigger Homunculus Horde copy.

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Quick Study
            humanbattlefield=Homunculus Horde;Island;Island;Island
            humanlibrary=Island;Island;Island;Island;Island;Island;Island;Island
            aibattlefield=Island
            ailibrary=Island;Island;Island;Island;Island
            """.trimIndent()

        fun MatchFlowHarness.castQuickStudyAndWaitForCopy(): Pair<forge.game.card.Card, Int> {
            assertSoftly {
                human
                    .getZone(ZoneType.Hand)
                    .cards
                    .map { it.name } shouldContain "Quick Study"
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .map { it.name } shouldContain "Homunculus Horde"
            }

            castSpellByName("Quick Study").shouldBeTrue()

            // Pass until a token copy appears
            repeat(15) {
                val tokens = human.getZone(ZoneType.Battlefield).cards.filter { it.isToken }
                if (tokens.isNotEmpty()) return@repeat
                passPriority()
            }

            val copyToken =
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .firstOrNull { it.isToken }
                    .shouldNotBeNull()
            val copyIid = human.battlefield.iid(copyToken)
            return copyToken to copyIid
        }

        session("Homunculus Horde copy gets source grpId and isCopy", puzzle = homunculusPuzzle) {
            val (copyToken, copyIid) = castQuickStudyAndWaitForCopy()

            copyToken.copiedPermanent.shouldNotBeNull()
            copyToken.isToken.shouldBeTrue()

            val snapHom1 = GsmSnapshot.capture(game(), bridge, "test-homunculus", 1)
            val gsm =
                StateMapper
                    .buildFromSnapshot(
                        snapHom1,
                        1,
                        "test-homunculus",
                        bridge,
                        viewingSeatId = 1,
                        effectFacts = bridge.materializeEffectProjectionFacts(),
                        abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
                    ).gsm
            val copyObj =
                gsm.gameObjectsList
                    .firstOrNull { it.instanceId == copyIid }
                    .shouldNotBeNull()

            val hordeGrpId = bridge.cardRepository.findGrpIdByName("Homunculus Horde")!!
            assertSoftly {
                copyObj.grpId shouldBe hordeGrpId
                copyObj.overlayGrpId shouldBe hordeGrpId
                copyObj.objectSourceGrpId shouldBe hordeGrpId
                copyObj.isCopy shouldBe true
                copyObj.cardTypesList shouldContain wotc.mtgo.gre.external.messaging.Messages.CardType.Creature
                copyObj.power.value shouldBe 2
                copyObj.toughness.value shouldBe 2
            }
        }

        session("Homunculus Horde copy has NO TemporaryPermanent pAnn", puzzle = homunculusPuzzle) {
            val (copyToken, copyIid) = castQuickStudyAndWaitForCopy()

            // Permanent copy — no EOT sacrifice SVar
            copyToken.hasSVar("EndOfTurnLeavePlay") shouldBe false

            val snapHom2 = GsmSnapshot.capture(game(), bridge, "test-homunculus", 1)
            val gsm =
                StateMapper
                    .buildFromSnapshot(
                        snapHom2,
                        1,
                        "test-homunculus",
                        bridge,
                        viewingSeatId = 1,
                        effectFacts = bridge.materializeEffectProjectionFacts(),
                        abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
                    ).gsm
            val tempPerm =
                gsm.persistentAnnotationsList
                    .firstOrNull { ann ->
                        ann.typeList.contains(AnnotationType.TemporaryPermanent) &&
                            ann.affectorId == copyIid
                    }
            tempPerm.shouldBeNull()
        }
    })

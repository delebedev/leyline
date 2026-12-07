package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.mapping.ZoneIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf
import leyline.testkit.isTriggerOrder
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

/**
 * A modal triggered ability is one stack object from its mode choice to its
 * resolution: the mode request, the target request and the submission name
 * the same instance, and no state in between drops it, or anything else on the
 * stack, from the client's stack.
 */
class ModalTriggerSingleInstanceTest :
    SessionTest({
        val disputeBoard =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Deadly Dispute
            humanbattlefield=Swamp;Swamp;Shambling Ghast
            humanlibrary=Swamp;Swamp;Swamp
            aibattlefield=Raging Goblin
            ailibrary=Swamp;Swamp
            """.trimIndent()

        val shockBoard =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Shock
            humanbattlefield=Mountain;Shambling Ghast
            humanlibrary=Swamp;Swamp;Swamp
            aibattlefield=Raging Goblin
            ailibrary=Swamp;Swamp
            """.trimIndent()

        val orderedTriggersBoard =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Pyroclasm
            humanbattlefield=Mountain;Mountain;Shambling Ghast;Doomed Dissenter
            humanlibrary=Swamp;Swamp;Swamp
            aibattlefield=Craw Wurm
            ailibrary=Swamp;Swamp
            """.trimIndent()

        val hullbreakerBoard =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Shock
            humanbattlefield=Mountain;Hullbreaker Horror
            humanlibrary=Swamp;Swamp;Swamp
            aibattlefield=Raging Goblin
            ailibrary=Swamp;Swamp
            """.trimIndent()

        val tivitBoard =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Tivit, Seller of Secrets
            humanbattlefield=Plains;Island;Swamp;Plains;Island;Swamp
            humanlibrary=Swamp;Swamp;Swamp
            ailibrary=Swamp;Swamp
            """.trimIndent()

        val anthropedeBoard =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Anthropede;Forest
            humanbattlefield=Forest;Forest;Forest;Forest;Forest;Forest
            humanlibrary=Swamp;Swamp;Swamp
            ailibrary=Swamp;Swamp
            """.trimIndent()

        val opponentTriggerBoard =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Shock
            humanbattlefield=Mountain;Grizzly Bears
            humanlibrary=Swamp;Swamp;Swamp
            aibattlefield=Shambling Ghast
            ailibrary=Swamp;Swamp
            """.trimIndent()

        val qutrubBoard =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Qutrub Forayer
            humanbattlefield=Swamp;Swamp;Swamp
            humanlibrary=Swamp;Swamp;Swamp
            aigraveyard=Grizzly Bears;Centaur Courser
            ailibrary=Swamp;Swamp
            """.trimIndent()

        val harpoonerBoard =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Kraul Harpooner
            humanbattlefield=Forest;Forest
            humanlibrary=Forest;Forest;Forest
            aibattlefield=Wind Drake
            ailibrary=Island;Island
            """.trimIndent()

        fun List<GREToClientMessage>.states(): List<GameStateMessage> = filter { it.hasGameStateMessage() }.map { it.gameStateMessage }

        fun GameStateMessage.stackListing(): List<Int>? = zonesList.firstOrNull { it.zoneId == ZoneIds.STACK }?.objectInstanceIdsList

        fun GameStateMessage.resolves(id: Int): Boolean =
            annotationsList.any { AnnotationType.ResolutionStart in it.typeList && it.affectorId == id }

        /**
         * Every state from [from] on keeps [ids] on the stack until each resolves:
         * none deletes one or sends a stack listing without it before its
         * ResolutionStart.
         */
        fun MatchFlowHarness.assertStaysOnStack(
            from: Int,
            vararg ids: Int,
        ) {
            val live = ids.toMutableSet()
            for (state in allMessages.drop(from).states()) {
                if (live.isEmpty()) break
                val resolved = live.filter(state::resolves)
                val held = live - resolved.toSet()
                assertSoftly {
                    // protocol: CastingTimeOptionsReq.trigger-stays-listed
                    state.diffDeletedInstanceIdsList.filter { it in held }.shouldBeEmpty()
                    state.stackListing()?.let { listing -> held.filter { it !in listing }.shouldBeEmpty() }
                }
                live -= resolved.toSet()
            }
        }

        /**
         * The client's view after these states: each object's zone, and each zone's listing,
         * as the states replace them.
         */
        fun List<GREToClientMessage>.zoneView(): Pair<Map<Int, Int>, Map<Int, List<Int>>> {
            val objectZones = mutableMapOf<Int, Int>()
            val listings = mutableMapOf<Int, List<Int>>()
            for (state in states()) {
                state.diffDeletedInstanceIdsList.forEach(objectZones::remove)
                state.gameObjectsList.forEach { objectZones[it.instanceId] = it.zoneId }
                state.zonesList.forEach { listings[it.zoneId] = it.objectInstanceIdsList }
            }
            return objectZones to listings
        }

        /** The trigger the latest mode request names. */
        fun MatchFlowHarness.modalTrigger(): Int =
            allMessages
                .last { it.hasCastingTimeOptionsReq() }
                .castingTimeOptionsReq.castingTimeOptionReqList
                .single()
                .affectedId

        fun MatchFlowHarness.modeGrpIds(): List<Int> =
            allMessages
                .last { it.hasCastingTimeOptionsReq() }
                .castingTimeOptionsReq.castingTimeOptionReqList
                .single()
                .modalReq.modalOptionsList
                .map { it.grpId }

        /** The target requests and submissions from [from] on name [trigger] alone. */
        fun MatchFlowHarness.assertTargetingNames(
            from: Int,
            trigger: Int,
        ) {
            val since = allMessages.drop(from)
            val requests = since.filter { it.hasSelectTargetsReq() }
            val submissions =
                since.states().flatMap { it.annotationsList }.filter { AnnotationType.PlayerSubmittedTargets in it.typeList }
            val selecting =
                since.states().flatMap { it.annotationsList }.filter { AnnotationType.PlayerSelectingTargets in it.typeList }
            assertSoftly {
                requests.shouldNotBeEmpty()
                requests.map { it.selectTargetsReq.sourceId }.distinct() shouldContainExactly listOf(trigger)
                // protocol: PlayerSubmittedTargets.object-held
                // protocol: CastingTimeOptionsReq.trigger-target-source
                submissions.flatMap { it.affectedIdsList } shouldContainExactly listOf(trigger)
                selecting.flatMap { it.affectedIdsList }.distinct() shouldContainExactly listOf(trigger)
                // One announcement over the whole game: a trigger ordered with others is announced before its mode request.
                allMessages
                    .states()
                    .flatMap { it.annotationsList }
                    .filter { AnnotationType.AbilityInstanceCreated in it.typeList }
                    .flatMap { it.affectedIdsList }
                    .filter { it == trigger } shouldHaveSize 1
            }
        }

        /**
         * From [from] on, the trigger's stack object keeps the grpId the mode request's state gave it,
         * and every target request names the chosen mode by [modeGrpId].
         */
        fun MatchFlowHarness.assertModeIdentity(
            from: Int,
            trigger: Int,
            modeGrpId: Int,
        ) {
            val triggerGrpId =
                allMessages
                    .take(from)
                    .states()
                    .flatMap { it.gameObjectsList }
                    .last { it.instanceId == trigger }
                    .grpId
            val requests = allMessages.drop(from).filter { it.hasSelectTargetsReq() }.map { it.selectTargetsReq }
            assertSoftly {
                triggerGrpId shouldNotBe modeGrpId
                // protocol: CastingTimeOptionsReq.trigger-keeps-grpid
                allMessages
                    .drop(from)
                    .states()
                    .flatMap { it.gameObjectsList }
                    .filter { it.instanceId == trigger }
                    .map { it.grpId }
                    .distinct() shouldContainExactly listOf(triggerGrpId)
                // protocol: CastingTimeOptionsReq.trigger-target-mode-grpid
                requests.map { it.abilityGrpId }.distinct() shouldContainExactly listOf(modeGrpId)
                requests.flatMap { it.targetsList }.map { it.targetingAbilityGrpId }.distinct() shouldContainExactly listOf(modeGrpId)
            }
        }

        /** The spell the latest state shows on the stack. */
        fun MatchFlowHarness.spellOnStack(): Int =
            allMessages
                .states()
                .flatMap { it.gameObjectsList }
                .last { it.type == GameObjectType.Card && it.zoneId == ZoneIds.STACK }
                .instanceId

        fun MatchFlowHarness.castDisputeSacrificingGhast(): Int {
            val dispute = human.hand.iid("Deadly Dispute")
            submitAction(
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .first { it.actionType == ActionType.Cast && it.instanceId == dispute },
            )
            respondToEffectCost(listOf(human.battlefield.iid("Shambling Ghast")))
            return spellOnStack()
        }

        session("a targeted mode of a trigger from a creature sacrificed for a cost keeps one instance", puzzle = disputeBoard) {
            val spell = castDisputeSacrificingGhast()
            val from = allMessages.size
            val trigger = modalTrigger()
            val mode = modeGrpIds().first()
            val (_, listings) = allMessages.zoneView()
            respondModalChoice(listOf(mode))
            selectTargets(listOf(ai.battlefield.iid("Raging Goblin")))
            passUntilResolved(maxPasses = 8)

            assertSoftly {
                // protocol: IdentityAndZones.stack-top-first
                listings[ZoneIds.STACK] shouldContainExactly listOf(trigger, spell)
                assertModeIdentity(from, trigger, mode)
                assertTargetingNames(from, trigger)
                assertStaysOnStack(from, trigger, spell)
                "Raging Goblin" should beInGraveyardOf(ai)
            }
        }

        session("an untargeted mode keeps the spell being cast on the stack", puzzle = disputeBoard) {
            val spell = castDisputeSacrificingGhast()
            val from = allMessages.size
            val trigger = modalTrigger()
            respondModalChoice(listOf(modeGrpIds().last()))
            passUntilResolved(maxPasses = 8)

            assertSoftly {
                allMessages.drop(from).filter { it.hasSelectTargetsReq() }.shouldBeEmpty()
                assertStaysOnStack(from, trigger, spell)
            }
        }

        session("a mandatory trigger's mode request offers no cancel, and a cancel is refused", puzzle = disputeBoard) {
            castDisputeSacrificingGhast()
            val request = allMessages.last { it.hasCastingTimeOptionsReq() }
            val trigger = modalTrigger()
            cancelAction()
            val afterCancel = allMessages.size
            respondModalChoice(listOf(modeGrpIds().last()))
            passUntilResolved(maxPasses = 8)

            assertSoftly {
                // protocol: CastingTimeOptionsReq.trigger-no-cancel
                request.allowCancel shouldBe AllowCancel.None_a526
                request.allowUndo shouldBe false
                allMessages.take(afterCancel).states().none { trigger in it.diffDeletedInstanceIdsList } shouldBe true
                human.getZone(ZoneType.Battlefield).cards.count { it.name == "Treasure Token" } shouldBe 2
            }
        }

        session("a vote a trigger starts keeps an explicit no-cancel", puzzle = tivitBoard) {
            castSpellByName("Tivit, Seller of Secrets")
            passUntil(maxPasses = 6) { allMessages.any { it.hasCastingTimeOptionsReq() } }
            val vote = allMessages.last { it.hasCastingTimeOptionsReq() }
            assertSoftly {
                vote.allowCancel shouldBe AllowCancel.No_a526
                vote.allowUndo shouldBe false
            }
        }

        session("an effect choice a trigger makes keeps an explicit no-cancel", puzzle = anthropedeBoard) {
            castSpellByName("Anthropede")
            passUntil(maxPasses = 6) { allMessages.any { it.hasCastingTimeOptionsReq() } }
            val choice = allMessages.last { it.hasCastingTimeOptionsReq() }
            assertSoftly {
                choice.allowCancel shouldBe AllowCancel.No_a526
                choice.allowUndo shouldBe false
            }
        }

        session("a trigger that may choose nothing retires and keeps the spell on the stack", puzzle = hullbreakerBoard) {
            castSpellByName("Shock")
            selectTargets(listOf(ai.battlefield.iid("Raging Goblin")))
            passUntil(maxPasses = 6) { allMessages.any { it.hasCastingTimeOptionsReq() } }
            val spell = spellOnStack()
            val from = allMessages.size
            val trigger = modalTrigger()
            respondModalChoice(emptyList())

            val retired = allMessages.drop(from).states().first { trigger in it.diffDeletedInstanceIdsList }
            assertSoftly {
                retired.stackListing() shouldContainExactly listOf(spell)
                assertStaysOnStack(from, spell)
            }
        }

        session("a targeted mode of a dies trigger keeps one instance", puzzle = shockBoard) {
            castSpellByName("Shock")
            selectTargets(listOf(human.battlefield.iid("Shambling Ghast")))
            val from = allMessages.size
            val trigger = modalTrigger()
            val mode = modeGrpIds().first()
            respondModalChoice(listOf(mode))
            selectTargets(listOf(ai.battlefield.iid("Raging Goblin")))
            passUntilResolved(maxPasses = 8)

            assertSoftly {
                assertModeIdentity(from, trigger, mode)
                assertTargetingNames(from, trigger)
                assertStaysOnStack(from, trigger)
                "Raging Goblin" should beInGraveyardOf(ai)
            }
        }

        session("a mode with up to two targets keeps one instance", puzzle = qutrubBoard) {
            castSpellUntilCastingTimeOptionsReq("Qutrub Forayer")
            val from = allMessages.size
            val trigger = modalTrigger()
            val mode = modeGrpIds().last()
            respondModalChoice(listOf(mode))
            val graveyard = ai.getZone(ZoneType.Graveyard).cards.map { ai.graveyard.iid(it.name) }
            selectTargets(graveyard)
            passUntilResolved(maxPasses = 8)

            assertSoftly {
                assertModeIdentity(from, trigger, mode)
                assertTargetingNames(from, trigger)
                assertStaysOnStack(from, trigger)
                ai
                    .getZone(ZoneType.Exile)
                    .cards
                    .map { it.name }
                    .sorted() shouldBe listOf("Centaur Courser", "Grizzly Bears")
            }
        }

        session("a trigger whose target belongs to its sub-ability keeps one instance", puzzle = harpoonerBoard) {
            // Kraul Harpooner: the trigger's own effect (+X/+0) has no target; its fight sub-ability does.
            castSpellByName("Kraul Harpooner")
            passUntil(maxPasses = 6) { allMessages.any { it.hasSelectTargetsReq() } }
            val from = allMessages.indexOfFirst { it.hasSelectTargetsReq() }
            val trigger = allMessages[from].selectTargetsReq.sourceId
            selectTargets(listOf(ai.battlefield.iid("Wind Drake")))
            passUntilResolved(maxPasses = 8)

            val listed =
                allMessages.indexOfFirst {
                    it.hasGameStateMessage() &&
                        it.gameStateMessage.stackListing()?.contains(trigger) == true
                }
            assertSoftly {
                assertTargetingNames(listed, trigger)
                assertStaysOnStack(listed, trigger)
                "Wind Drake" should beInGraveyardOf(ai)
            }
        }

        for (ghastFirst in listOf(true, false)) {
            val pick = if (ghastFirst) "first" else "second"
            session(
                "a modal trigger ordered with another dies trigger keeps one instance (Ghast picked $pick)",
                puzzle = orderedTriggersBoard,
                fullControl = true,
            ) {
                val ghast = human.battlefield.iid("Shambling Ghast")
                castSpellByName("Pyroclasm")
                passUntil(maxPasses = 6) { allMessages.any { it.isTriggerOrder() } }
                val order = allMessages.last { it.isTriggerOrder() }
                val objects = allMessages.states().flatMap { it.gameObjectsList }
                // Each Pending ability's parent is its source's battlefield instance.
                val ghastPending = order.selectNReq.idsList.single { id -> objects.last { it.instanceId == id }.parentId == ghast }
                val other = order.selectNReq.idsList.single { it != ghastPending }
                respondToSelectN(listOf(if (ghastFirst) ghastPending else other))
                passUntil(maxPasses = 6) { allMessages.any { it.hasCastingTimeOptionsReq() } }
                val from = allMessages.size
                val trigger = modalTrigger()
                val mode = modeGrpIds().first()
                val (objectZones, listings) = allMessages.zoneView()
                respondModalChoice(listOf(mode))
                selectTargets(listOf(ai.battlefield.iid("Craw Wurm")))
                passUntil(maxPasses = 12) { game().stack.isEmpty }
                assertSoftly {
                    trigger shouldBe ghastPending
                    // protocol: CastingTimeOptionsReq.affected-object
                    // protocol: IdentityAndZones.stack-top-first
                    objectZones[trigger] shouldBe ZoneIds.STACK
                    listings[ZoneIds.PENDING].orEmpty() shouldNotContain trigger
                    if (ghastFirst) {
                        listings[ZoneIds.STACK] shouldContainExactly listOf(trigger)
                        listings[ZoneIds.PENDING].orEmpty() shouldContainExactly listOf(other)
                    } else {
                        listings[ZoneIds.STACK] shouldContainExactly listOf(trigger, other)
                    }
                    // The trigger does not go back to Pending while it is targeted and placed.
                    allMessages
                        .drop(from)
                        .states()
                        .flatMap { it.gameObjectsList }
                        .filter { it.instanceId == trigger }
                        .none { it.zoneId == ZoneIds.PENDING } shouldBe true
                    assertTargetingNames(from, trigger)
                    assertModeIdentity(from, trigger, mode)
                    assertStaysOnStack(from, trigger)
                    human.getZone(ZoneType.Battlefield).cards.count { it.name == "Zombie Token" } shouldBe 1
                    ai
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .single { it.name == "Craw Wurm" }
                        .netPower shouldBe 5
                }
            }
        }

        val copiedModalTriggerBoard =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Chameleon, Master of Disguise
            humanbattlefield=Island;Island;Island;Island;Grizzly Bears;Jin Sakai, Ghost of Tsushima
            humanlibrary=Island;Island;Island
            ailibrary=Swamp;Swamp
            """.trimIndent()

        val copyOfCopyBoard =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Chameleon, Master of Disguise;Sakashima the Impostor
            humanbattlefield=Island;Island;Island;Island;Island;Island;Island;Island;Trufflesnout
            humanlibrary=Island;Island;Island
            ailibrary=Swamp;Swamp
            """.trimIndent()

        val copiedOriginChangesBoard =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Clone;Cytoshape
            humanbattlefield=Island;Island;Island;Island;Island;Forest;Forest;Fervor;Grizzly Bears;Elder Gargaroth
            humanlibrary=Island;Island;Island
            ailibrary=Swamp;Swamp
            """.trimIndent()

        val copiedEntersTriggerBoard =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Chameleon, Master of Disguise
            humanbattlefield=Island;Island;Island;Island;Trufflesnout
            humanlibrary=Island;Island;Island
            ailibrary=Swamp;Swamp
            """.trimIndent()

        session("a copy's modal enters trigger asks the modes of the card it copies", puzzle = copiedEntersTriggerBoard) {
            castSpellByName("Chameleon, Master of Disguise")
            passUntil(maxPasses = 4) { allMessages.last().type == GREMessageType.OptionalActionMessage_695e }
            respondToOptionalAction(true)
            respondToSelectN(listOf(human.battlefield.iid("Trufflesnout")))
            passUntil(maxPasses = 4) { allMessages.any { it.hasCastingTimeOptionsReq() } }
            val from = allMessages.size
            val trigger = modalTrigger()
            respondModalChoice(listOf(modeGrpIds().last()))
            passUntilResolved(maxPasses = 8)

            assertSoftly {
                assertStaysOnStack(from, trigger)
                human.life shouldBe 24
            }
        }

        session(
            "a renamed copy of a renamed copy asks the modes of the card at the end of the chain",
            puzzle = copyOfCopyBoard,
            fullControl = true,
        ) {
            castSpellByName("Chameleon, Master of Disguise")
            passUntil(maxPasses = 4) { allMessages.last().type == GREMessageType.OptionalActionMessage_695e }
            respondToOptionalAction(true)
            respondToSelectN(listOf(human.battlefield.iid("Trufflesnout")))
            passUntil(maxPasses = 4) { allMessages.any { it.hasCastingTimeOptionsReq() } }
            respondModalChoice(listOf(modeGrpIds().last()))
            passUntil(maxPasses = 8) { game().stack.isEmpty }
            castSpellByName("Sakashima the Impostor")
            passUntil(maxPasses = 4) { allMessages.last().type == GREMessageType.OptionalActionMessage_695e }
            respondToOptionalAction(true)
            respondToSelectN(listOf(human.battlefield.iid("Chameleon, Master of Disguise")))
            passUntil(maxPasses = 4) { allMessages.count { it.hasCastingTimeOptionsReq() } == 2 }
            // Sakashima copies Chameleon, which copies Trufflesnout; neither copy's grpId lists modes.
            val from = allMessages.size
            val trigger = modalTrigger()
            respondModalChoice(listOf(modeGrpIds().last()))
            passUntil(maxPasses = 8) { game().stack.isEmpty }

            assertSoftly {
                assertStaysOnStack(from, trigger)
                human.life shouldBe 28
            }
        }

        session(
            "a copy asks the modes it copied after the original becomes a copy of another creature",
            puzzle = copiedOriginChangesBoard,
            fullControl = true,
        ) {
            castSpellByName("Clone")
            passUntil(maxPasses = 4) { allMessages.last().type == GREMessageType.OptionalActionMessage_695e }
            respondToOptionalAction(true)
            respondToSelectN(listOf(human.battlefield.iid("Elder Gargaroth")))
            passUntil(maxPasses = 4) { human.getZone(ZoneType.Battlefield).cards.count { it.name == "Elder Gargaroth" } == 2 }
            val original = human.getZone(ZoneType.Battlefield).cards.single { it.name == "Elder Gargaroth" && !it.isCloned }
            val clone = human.getZone(ZoneType.Battlefield).cards.single { it.isCloned }
            castSpellByName("Cytoshape")
            selectTargets(listOf(bridge.instanceId(original)))
            passUntil(maxPasses = 4) { allMessages.last().hasSelectNReq() }
            respondToSelectN(listOf(human.battlefield.iid("Grizzly Bears")))
            passUntil(maxPasses = 4) { original.name == "Grizzly Bears" }
            passUntil(maxPasses = 6) { allMessages.last().hasDeclareAttackersReq() }
            declareAttackers(listOf(bridge.instanceId(clone)))
            passUntil(maxPasses = 4) { allMessages.any { it.hasCastingTimeOptionsReq() } }

            modeGrpIds() shouldHaveSize 3
        }

        session(
            "a copy's modal trigger asks its modes like the original's, and both triggers keep one instance",
            puzzle = copiedModalTriggerBoard,
            fullControl = true,
        ) {
            // Chameleon enters as a copy of Jin Sakai under its own name, so its trigger's modes are Jin Sakai's.
            castSpellByName("Chameleon, Master of Disguise")
            passUntil(maxPasses = 4) { allMessages.last().type == GREMessageType.OptionalActionMessage_695e }
            respondToOptionalAction(true)
            respondToSelectN(listOf(human.battlefield.iid("Jin Sakai, Ghost of Tsushima")))
            passUntil(maxPasses = 6) { allMessages.last().hasDeclareAttackersReq() }
            declareAttackers(listOf(human.battlefield.iid("Grizzly Bears")))
            val from = allMessages.size
            val first = modalTrigger()
            val standoff = modeGrpIds().first()
            respondModalChoice(listOf(standoff))
            passUntil(maxPasses = 4) { allMessages.drop(from).count { it.hasCastingTimeOptionsReq() } == 2 }
            val second = modalTrigger()
            respondModalChoice(listOf(modeGrpIds().first()))
            passUntil(maxPasses = 12) { game().stack.isEmpty }

            assertSoftly {
                listOf(first, second).distinct() shouldHaveSize 2
                assertStaysOnStack(from, first, second)
                human.battlefield.card("Grizzly Bears").hasDoubleStrike() shouldBe true
            }
        }

        session("the opponent's modal trigger keeps one instance in this seat's view", puzzle = opponentTriggerBoard) {
            castSpellByName("Shock")
            val from = allMessages.size
            selectTargets(listOf(ai.battlefield.iid("Shambling Ghast")))
            passUntilResolved(maxPasses = 8)

            val created =
                allMessages
                    .drop(from)
                    .states()
                    .flatMap { it.annotationsList }
                    .filter { AnnotationType.AbilityInstanceCreated in it.typeList && it.affectorId != 0 }
                    .flatMap { it.affectedIdsList }
                    .filter { id -> allMessages.drop(from).states().any { it.resolves(id) } }
            created shouldHaveSize 1
            val trigger = created.single()
            val listed =
                allMessages.indexOfFirst { it.hasGameStateMessage() && it.gameStateMessage.stackListing()?.contains(trigger) == true }
            assertStaysOnStack(listed, trigger)
        }
    })

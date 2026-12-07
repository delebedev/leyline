package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.mapping.ZoneIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beOnBattlefieldOf
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

/**
 * A targeted activated ability is one stack object from its target request to
 * its resolution: the cost choices and further target requests between them
 * keep it on the stack under the instance the target request names, and the
 * submitted targets are announced for that instance.
 */
class ActivatedAbilitySubmittedTargetsTest :
    SessionTest({
        fun board(
            battlefield: String,
            graveyard: String = "",
            hand: String = "",
            aiBattlefield: String = "Centaur Courser",
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=$hand
            humanbattlefield=$battlefield
            humangraveyard=$graveyard
            humanlibrary=Swamp;Swamp;Swamp;Swamp;Swamp;Swamp;Swamp;Swamp
            aibattlefield=$aiBattlefield
            ailibrary=Swamp;Swamp;Swamp;Swamp;Swamp;Swamp;Swamp;Swamp
            """.trimIndent()

        fun MatchFlowHarness.states(from: Int): List<GameStateMessage> =
            allMessages.drop(from).filter { it.hasGameStateMessage() }.map { it.gameStateMessage }

        fun GameStateMessage.rows(type: AnnotationType) = annotationsList.filter { type in it.typeList }

        /** The ability instance the first target request after [from] names. */
        fun MatchFlowHarness.stagedAbility(from: Int): Int =
            allMessages
                .drop(from)
                .first { it.hasSelectTargetsReq() }
                .selectTargetsReq.sourceId

        /**
         * From [from] on, [ability] is the only instance announced for [sourceCard]'s
         * activation; no state deletes it or parks it in Limbo before it resolves; and the
         * submitted targets name it once.
         */
        fun MatchFlowHarness.assertOneInstance(
            from: Int,
            sourceCard: Int,
            ability: Int,
        ) {
            val states = states(from)
            val untilResolved = states.takeWhile { state -> state.rows(AnnotationType.ResolutionStart).none { it.affectorId == ability } }
            assertSoftly {
                states.flatMap { it.rows(AnnotationType.AbilityInstanceCreated) }.filter { it.affectorId == sourceCard }.flatMap {
                    it.affectedIdsList
                } shouldContainExactly listOf(ability)
                untilResolved.flatMap { it.diffDeletedInstanceIdsList } shouldNotContain ability
                untilResolved
                    .mapNotNull { state -> state.zonesList.firstOrNull { it.zoneId == ZoneIds.LIMBO } }
                    .flatMap { it.objectInstanceIdsList } shouldNotContain ability
                // protocol: PlayerSubmittedTargets.object-held
                states.flatMap { it.rows(AnnotationType.PlayerSubmittedTargets) }.flatMap { it.affectedIdsList } shouldContainExactly
                    listOf(ability)
                states.flatMap { it.rows(AnnotationType.ResolutionStart) }.map { it.affectorId } shouldContainExactly listOf(ability)
            }
        }

        session(
            "a sacrifice cost chosen after the target keeps the activation on the stack",
            puzzle = board("Altar of Dementia;Grizzly Bears"),
        ) {
            val from = allMessages.size
            activateAbility("Altar of Dementia")
            val ability = stagedAbility(from)
            selectTargets(listOf(2))
            allMessages.last().hasPayCostsReq() shouldBe true
            respondToEffectCost(listOf(human.battlefield.iid("Grizzly Bears")))
            passUntilResolved(maxPasses = 4)

            assertSoftly {
                assertOneInstance(from, human.battlefield.iid("Altar of Dementia"), ability)
                "Grizzly Bears" should beInGraveyardOf(human)
                ai.getZone(ZoneType.Graveyard).cards.size shouldBe 2
            }
        }

        session(
            "a discard cost chosen after the target keeps the activation on the stack",
            puzzle = board("Liliana the Faultless;Grizzly Bears;Swamp", hand = "Swamp"),
        ) {
            val from = allMessages.size
            activateAbility("Liliana the Faultless")
            val ability = stagedAbility(from)
            selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
            allMessages.last().hasSelectNReq() shouldBe true
            respondToSelectN(listOf(human.hand.iid("Swamp")))
            passUntilResolved(maxPasses = 4)

            assertSoftly {
                assertOneInstance(from, human.battlefield.iid("Liliana the Faultless"), ability)
                human.getZone(ZoneType.Hand).cards.shouldBeEmpty()
            }
        }

        session(
            "an exile cost chosen after the target keeps the activation on the stack",
            puzzle = board("Altar of Bhaal;Grizzly Bears;Swamp;Swamp;Swamp", graveyard = "Centaur Courser"),
        ) {
            val from = allMessages.size
            activateAbility("Altar of Bhaal")
            val ability = stagedAbility(from)
            selectTargets(listOf(human.graveyard.iid("Centaur Courser")))
            selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
            passUntilResolved(maxPasses = 4)

            assertSoftly {
                assertOneInstance(from, human.battlefield.iid("Altar of Bhaal"), ability)
                human.getZone(ZoneType.Battlefield).cards.map { it.name } shouldContainExactly
                    listOf("Altar of Bhaal", "Swamp", "Swamp", "Swamp", "Centaur Courser")
            }
        }

        session(
            "a second target that belongs to a sub-ability names the activation",
            puzzle = board("Goblin Welder;Ornithopter", graveyard = "Memnite"),
        ) {
            val from = allMessages.size
            activateAbility("Goblin Welder")
            val ability = stagedAbility(from)
            selectTargets(listOf(human.battlefield.iid("Ornithopter")))
            selectTargets(listOf(human.graveyard.iid("Memnite")))
            passUntilResolved(maxPasses = 4)

            val requests = allMessages.drop(from).filter { it.hasSelectTargetsReq() }.map { it.selectTargetsReq }
            val abilityGrpIds =
                states(from)
                    .flatMap { it.gameObjectsList }
                    .filter { it.instanceId == ability }
                    .map { it.grpId }
                    .distinct()
            assertSoftly {
                requests.map { it.sourceId }.distinct() shouldContainExactly listOf(ability)
                states(from)
                    .flatMap { it.rows(AnnotationType.PlayerSelectingTargets) }
                    .flatMap { it.affectedIdsList }
                    .distinct() shouldContainExactly listOf(ability)
                abilityGrpIds.size shouldBe 1
                abilityGrpIds.single() shouldNotBe 0
                assertOneInstance(from, human.battlefield.iid("Goblin Welder"), ability)
                human.getZone(ZoneType.Battlefield).cards.map { it.name } shouldContainExactly listOf("Goblin Welder", "Memnite")
            }
        }

        session(
            "a targeted mode of an activated ability keeps the activation one stack object",
            puzzle = board("Goblin Cratermaker;Mountain", aiBattlefield = "Grizzly Bears"),
        ) {
            val from = allMessages.size
            val source = human.battlefield.iid("Goblin Cratermaker")
            activateAbility("Goblin Cratermaker")
            val modeRequestAt = allMessages.indexOfLast { it.hasCastingTimeOptionsReq() }
            val modeRow =
                allMessages[modeRequestAt]
                    .castingTimeOptionsReq.castingTimeOptionReqList
                    .single()
            val mode =
                modeRow.modalReq.modalOptionsList
                    .single()
                    .grpId
            respondModalChoice(listOf(mode))
            val ability = stagedAbility(from)
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            passUntilResolved(maxPasses = 4)

            val requests = allMessages.drop(from).filter { it.hasSelectTargetsReq() }.map { it.selectTargetsReq }
            val abilityGrpIds =
                states(from)
                    .flatMap { it.gameObjectsList }
                    .filter { it.instanceId == ability }
                    .map { it.grpId }
                    .distinct()
            val stackBeforeMode =
                allMessages
                    .take(modeRequestAt)
                    .last { message ->
                        message.hasGameStateMessage() &&
                            message.gameStateMessage.zonesList.any { it.zoneId == ZoneIds.STACK }
                    }.gameStateMessage.zonesList
                    .single { it.zoneId == ZoneIds.STACK }
            assertSoftly {
                // protocol: CastingTimeOptionsReq.affected-object
                modeRow.affectedId shouldBe ability
                modeRow.affectorId shouldBe ability
                stackBeforeMode.objectInstanceIdsList shouldContain ability
                requests.flatMap { it.targetsList }.map { it.targetingAbilityGrpId }.distinct() shouldContainExactly listOf(mode)
                // The stack object is the activation, with its own grpId; only the target request names the mode.
                abilityGrpIds.size shouldBe 1
                abilityGrpIds.single() shouldNotBe mode
                assertOneInstance(from, source, ability)
                "Grizzly Bears" should beInGraveyardOf(ai)
            }
        }

        session(
            "an untargeted mode with a cost after it keeps the activation one stack object",
            puzzle = board("Lobelia, Defender of Bag End;Ornithopter"),
        ) {
            val from = allMessages.size
            val source = human.battlefield.iid("Lobelia, Defender of Bag End")
            activateAbility("Lobelia, Defender of Bag End")
            val modeRow =
                allMessages
                    .last { it.hasCastingTimeOptionsReq() }
                    .castingTimeOptionsReq.castingTimeOptionReqList
                    .single()
            val ability = modeRow.affectedId
            respondModalChoice(
                listOf(
                    modeRow.modalReq.modalOptionsList
                        .last()
                        .grpId,
                ),
            )
            allMessages.last().hasPayCostsReq() shouldBe true
            respondToEffectCost(listOf(human.battlefield.iid("Ornithopter")))
            passUntilResolved(maxPasses = 4)

            val states = states(from)
            val untilResolved = states.takeWhile { state -> state.rows(AnnotationType.ResolutionStart).none { it.affectorId == ability } }
            assertSoftly {
                ability shouldNotBe source
                states.flatMap { it.rows(AnnotationType.AbilityInstanceCreated) }.filter { it.affectorId == source }.flatMap {
                    it.affectedIdsList
                } shouldContainExactly listOf(ability)
                untilResolved.flatMap { it.diffDeletedInstanceIdsList } shouldNotContain ability
                states.flatMap { it.rows(AnnotationType.PlayerSubmittedTargets) }.shouldBeEmpty()
                states.flatMap { it.rows(AnnotationType.ResolutionStart) }.map { it.affectorId } shouldContainExactly listOf(ability)
                "Ornithopter" should beInGraveyardOf(human)
            }
        }

        session(
            "a cancel at the mode request retires the staged activation",
            puzzle = board("Goblin Cratermaker;Mountain", aiBattlefield = "Grizzly Bears"),
        ) {
            val from = allMessages.size
            activateAbility("Goblin Cratermaker")
            val ability =
                allMessages
                    .last { it.hasCastingTimeOptionsReq() }
                    .castingTimeOptionsReq.castingTimeOptionReqList
                    .single()
                    .affectedId
            cancelAction()

            val lastListing = states(from).last { state -> state.zonesList.any { it.zoneId == ZoneIds.STACK } }
            assertSoftly {
                ability shouldNotBe human.battlefield.iid("Goblin Cratermaker")
                // The staged instance retires once Forge has taken the cancel and given priority back.
                allMessages.drop(from).any { it.hasActionsAvailableReq() } shouldBe true
                lastListing.zonesList.single { it.zoneId == ZoneIds.STACK }.objectInstanceIdsList shouldNotContain ability
                states(from).flatMap { it.diffDeletedInstanceIdsList } shouldContain ability
                "Grizzly Bears" should beOnBattlefieldOf(ai)
                "Goblin Cratermaker" should beOnBattlefieldOf(human)
            }
        }

        session(
            "a cost cancelled after the target retires the staged activation",
            puzzle = board("Altar of Dementia;Grizzly Bears"),
        ) {
            val from = allMessages.size
            activateAbility("Altar of Dementia")
            val ability = stagedAbility(from)
            selectTargets(listOf(2))
            allMessages.last().hasPayCostsReq() shouldBe true
            cancelAction()

            val states = states(from)
            val lastListing = states.last { state -> state.zonesList.any { it.zoneId == ZoneIds.STACK } }
            assertSoftly {
                allMessages.last().hasActionsAvailableReq() shouldBe true
                states.flatMap { it.rows(AnnotationType.PlayerSubmittedTargets) }.shouldBeEmpty()
                lastListing.zonesList.single { it.zoneId == ZoneIds.STACK }.objectInstanceIdsList shouldNotContain ability
                states.flatMap { it.rows(AnnotationType.AbilityInstanceDeleted) }.flatMap { it.affectedIdsList }.shouldNotBeEmpty()
                "Grizzly Bears" should beOnBattlefieldOf(human)
            }
        }
    })

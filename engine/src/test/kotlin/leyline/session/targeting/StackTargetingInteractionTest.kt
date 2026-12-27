package leyline.session.targeting

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.types.SeatId
import leyline.game.bundle.InvariantSelection
import leyline.game.mapping.ZoneIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.ValidatingMessageSink
import leyline.testkit.after
import leyline.testkit.annotationsOfType
import leyline.testkit.detailInt
import leyline.testkit.firstGameObjectByIid
import leyline.testkit.gameStateMessages
import leyline.testkit.persistentAnnotationsOfType
import leyline.tooling.headless.StackTargetSubmissionCheck
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import forge.game.zone.ZoneType as ForgeZoneType

class StackTargetingInteractionTest :
    SessionTest({
        fun MatchFlowHarness.latestTargetCandidateIds(): List<Int> =
            allMessages
                .last { it.hasSelectTargetsReq() }
                .selectTargetsReq
                .targetsList
                .flatMap { it.targetsList }
                .map { it.targetInstanceId }
                .filter { it > OPPONENT_SEAT }

        fun MatchFlowHarness.targetPromptDebug(cardName: String): String {
            val prompts =
                allMessages
                    .filter { it.hasSelectTargetsReq() }
                    .takeLast(3)
                    .map { msg ->
                        val ids =
                            msg.selectTargetsReq.targetsList
                                .flatMap { it.targetsList }
                                .map { it.targetInstanceId }
                        val names = ids.map { iid -> iid to (cardByIid(iid)?.name ?: "<no card>") }
                        "gs=${msg.gameStateId} source=${msg.selectTargetsReq.sourceId} ids=$names"
                    }
            val history =
                bridge
                    .promptBridge(SeatId(HUMAN_SEAT))
                    .history
                    .takeLast(5)
                    .map { "${it.promptType}/${it.semantic} ${it.message} candidates=${it.candidateCount} result=${it.result}" }
            return "Expected target '$cardName'. prompts=$prompts history=$history"
        }

        fun MatchFlowHarness.latestTargetIidByCardName(cardName: String): Int {
            val found =
                waitFor(timeoutMs = 2_000L) {
                    drainSink()
                    latestTargetCandidateIds().any { iid -> cardByIid(iid)?.name == cardName }
                }
            withClue(targetPromptDebug(cardName)) { found.shouldBeTrue() }
            val candidateIds = latestTargetCandidateIds()
            return findInstanceId(candidateIds, cardName)
        }

        fun MatchFlowHarness.latestTargetSourceName(): String? {
            val sourceId =
                allMessages
                    .last { it.hasSelectTargetsReq() }
                    .selectTargetsReq
                    .sourceId
            return cardByIid(sourceId)?.name
        }

        session(
            "Counterspell can target the lower of two Lightning Bolts",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Lightning Bolt;Lightning Bolt;Counterspell
                humanbattlefield=Mountain;Mountain;Island;Island
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Plains;Plains;Plains
                """,
        ) {
            castSpellByName("Lightning Bolt").shouldBeTrue()
            selectTargets(listOf(HUMAN_SEAT))
            castSpellByName("Lightning Bolt").shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))
            val bolt = bridge.instanceId(game().stack.last().sourceCard)
            val newerBolt = bridge.instanceId(game().stack.first().sourceCard)
            castSpellByName("Counterspell").shouldBeTrue()
            latestTargetCandidateIds().toSet() shouldBe setOf(bolt, newerBolt)
            val request = allMessages.last { it.hasSelectTargetsReq() }.selectTargetsReq
            val selection = request.targetsList.single()
            selectTargets(listOf(bolt))
            hasPendingAction().shouldBeTrue()

            // protocol: TargetSpec.persistent, TargetSpec.request-group, TargetSpec.one-row-per-group
            val targets = allMessages.persistentAnnotationsOfType(AnnotationType.TargetSpec)
            targets.first { it.affectorId == bolt }.affectedIdsList shouldBe listOf(HUMAN_SEAT)
            val counter = targets.single { it.affectorId == request.sourceId }
            assertSoftly {
                counter.affectedIdsList shouldBe listOf(bolt)
                counter.detailInt("index") shouldBe selection.targetIdx
                counter.detailInt("promptId") shouldBe selection.prompt.promptId
                counter.detailInt("abilityGrpId") shouldBe selection.targetingAbilityGrpId
                allMessages.gameStateMessages().none { counter.id in it.diffDeletedPersistentAnnotationIdsList }.shouldBeTrue()
            }

            passUntilResolved()
            val retired = allMessages.gameStateMessages().single { counter.id in it.diffDeletedPersistentAnnotationIdsList }
            assertSoftly {
                retired.annotationsList
                    .any {
                        AnnotationType.ResolutionComplete in it.typeList && it.affectorId == counter.affectorId
                    }.shouldBeTrue()
                human.life shouldBe 20
                ai.life shouldBe 17
            }
        }

        session(
            "a stack target belongs to the paid activation when another spell shares its source name",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Lightning Bolt;Vodalian Hexcatcher
                humanbattlefield=Vodalian Hexcatcher;Merfolk Trickster;Mountain;Island;Island
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Plains;Plains;Plains
                """,
        ) {
            val permanent = human.battlefield.iid("Vodalian Hexcatcher")
            val sacrifice = human.battlefield.iid("Merfolk Trickster")
            castSpellByName("Lightning Bolt").shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))
            assertSoftly {
                castSpellByName("Vodalian Hexcatcher").shouldBeTrue()
                game().stackZone.size() shouldBe 2
                activateAbility("Vodalian Hexcatcher").shouldBeTrue()
            }
            val bolt = latestTargetIidByCardName("Lightning Bolt")
            val request = allMessages.last { it.hasSelectTargetsReq() }.selectTargetsReq
            val group = request.targetsList.single()
            val submitted = after { selectTargets(listOf(bolt)) }
            submitted.expectOnePayCostsReq()
            // protocol: TargetSpec.persistent, TargetSpec.request-group, TargetSpec.one-row-per-group
            submitted.messages
                .persistentAnnotationsOfType(AnnotationType.TargetSpec)
                .filter { bolt in it.affectedIdsList }
                .map { it.affectorId } shouldBe listOf(request.sourceId)

            respondToEffectCost(listOf(sacrifice))
            val target =
                allMessages
                    .persistentAnnotationsOfType(AnnotationType.TargetSpec)
                    .last { bolt in it.affectedIdsList }
            val activation = checkNotNull(allMessages.firstGameObjectByIid(target.affectorId))
            assertSoftly {
                activation.type shouldBe GameObjectType.Ability
                activation.zoneId shouldBe ZoneIds.STACK
                activation.parentId shouldBe permanent
                target.affectorId shouldBe request.sourceId
                target.affectedIdsList shouldBe listOf(bolt)
                target.detailInt("index") shouldBe group.targetIdx
                target.detailInt("promptId") shouldBe group.prompt.promptId
            }
        }

        session(
            "targeted instant can be cast while another targeted instant is on stack",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Shock;Lightning Bolt
                humanbattlefield=Mountain;Mountain
                humanlibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                ailibrary=Plains;Plains;Plains;Plains;Plains
                """,
        ) {
            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))

            assertSoftly {
                hasPendingAction().shouldBeTrue()
                castSpellByName("Lightning Bolt").shouldBeTrue()

                human
                    .getZone(ForgeZoneType.Hand)
                    .cards
                    .any { it.name == "Lightning Bolt" }
                    .shouldBeFalse()
                game().stackZone.size() shouldBe 2
            }
        }

        session(
            "Make Disappear without Casualty counters the only stack spell",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Shock;Make Disappear
                humanbattlefield=Grizzly Bears;Mountain;Island;Island
                humanlibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                ailibrary=Plains;Plains;Plains;Plains;Plains
                """,
        ) {
            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))

            castSpellByName("Make Disappear").shouldBeTrue()
            respondToOptionalCost(0)
            latestTargetSourceName() shouldBe "Make Disappear"
            val shockTarget = latestTargetIidByCardName("Shock")
            holdNextOptionalAction()
            selectTargets(listOf(shockTarget))
            passUntilResolved(maxPasses = 10)
            respondToOptionalAction(false)
            passUntilResolved(maxPasses = 10)

            ai.life shouldBe 20
        }

        session(
            "required stack target stays distinct from cancelling the counterspell",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Shock;It'll Quench Ya!
                humanbattlefield=Mountain;Island;Island
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Plains;Plains;Plains
                """,
        ) {
            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))

            castSpellByName("It'll Quench Ya!").shouldBeTrue()
            val prompt = allMessages.last { it.hasSelectTargetsReq() }
            val selection = prompt.selectTargetsReq.targetsList.single()
            val shockTarget = latestTargetIidByCardName("Shock")
            assertSoftly {
                selection.minTargets shouldBe 1
                selection.maxTargets shouldBe 1
                prompt.allowCancel shouldBe AllowCancel.Abort
            }
            holdNextOptionalAction()
            selectTargets(listOf(shockTarget))
            passUntilResolved(maxPasses = 10)
            respondToOptionalAction(false)
            passUntilResolved(maxPasses = 10)

            assertSoftly {
                ai.life shouldBe 20
                human.graveyard.card("Shock").name shouldBe "Shock"
                human.graveyard.card("It'll Quench Ya!").name shouldBe "It'll Quench Ya!"
            }
        }

        session(
            "cancelling a required stack target restores the parent cast without paying mana",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Shock;It'll Quench Ya!
                humanbattlefield=Mountain;Island;Island
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Plains;Plains;Plains
                """,
        ) {
            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))
            val tappedBeforeCounterspell =
                human
                    .getZone(ForgeZoneType.Battlefield)
                    .cards
                    .filter { it.isLand && it.isTapped }
                    .map { it.id }
                    .toSet()
            castSpellByName("It'll Quench Ya!").shouldBeTrue()

            cancelAction()

            assertSoftly {
                human.hand.card("It'll Quench Ya!").name shouldBe "It'll Quench Ya!"
                human
                    .getZone(ForgeZoneType.Battlefield)
                    .cards
                    .filter { it.isLand && it.isTapped }
                    .map { it.id }
                    .toSet() shouldBe tappedBeforeCounterspell
                game().stackZone.size() shouldBe 1
            }
        }

        session(
            "Make Disappear with Casualty can counter two stack spells",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Shock;Lightning Bolt;Make Disappear
                humanbattlefield=Grizzly Bears;Mountain;Mountain;Island;Island
                humanlibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                ailibrary=Plains;Plains;Plains;Plains;Plains
                """,
        ) {
            val bearIid = human.battlefield.iid("Grizzly Bears")

            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))
            castSpellByName("Lightning Bolt").shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))

            castSpellByName("Make Disappear").shouldBeTrue()
            respondToOptionalCost(1)
            latestTargetSourceName() shouldBe "Make Disappear"
            val originalPrompt = allMessages.last { it.hasSelectTargetsReq() }.selectTargetsReq
            val boltTarget = latestTargetIidByCardName("Lightning Bolt")
            selectTargets(listOf(boltTarget))
            respondToEffectCost(listOf(bearIid))
            passUntil(maxPasses = 4) { bridge.cutCoordinator.targeting.current() != null }.shouldBeTrue()
            val copyPrompt = allMessages.last { it.hasSelectTargetsReq() }.selectTargetsReq
            val copy = checkNotNull(allMessages.firstGameObjectByIid(copyPrompt.sourceId))
            assertSoftly {
                // protocol: SelectTargetsReq.copy-source, SelectTargetsReq.echo
                copyPrompt.sourceId shouldNotBe originalPrompt.sourceId
                copy.type shouldBe GameObjectType.Card
                copy.zoneId shouldBe ZoneIds.STACK
                copy.isCopy.shouldBeTrue()
                copyPrompt.abilityGrpId shouldBe originalPrompt.abilityGrpId
                copyPrompt.abilityGrpId shouldNotBe 0
                copyPrompt.targetsList.single().targetingAbilityGrpId shouldBe
                    originalPrompt.targetsList.single().targetingAbilityGrpId
            }
            val shockTarget = latestTargetIidByCardName("Shock")
            holdNextOptionalAction()
            val selection = after { selectTargets(listOf(shockTarget)) }
            val echo = selection.messages.single { it.hasSelectTargetsReq() }.selectTargetsReq
            val submitted = selection.messages.annotationsOfType(AnnotationType.PlayerSubmittedTargets).single()
            val target =
                selection.messages
                    .persistentAnnotationsOfType(
                        AnnotationType.TargetSpec,
                    ).single { it.affectorId == copy.instanceId }
            val originalTarget =
                allMessages.persistentAnnotationsOfType(AnnotationType.TargetSpec).last { it.affectorId == originalPrompt.sourceId }
            assertSoftly {
                echo.sourceId shouldBe copy.instanceId
                submitted.affectedIdsList shouldBe listOf(copy.instanceId)
                target.affectedIdsList shouldBe listOf(shockTarget)
                originalTarget.affectedIdsList shouldBe listOf(boltTarget)
            }
            passUntilResolved(maxPasses = 20)
            respondToOptionalAction(false)
            holdNextOptionalAction()
            passUntilResolved(maxPasses = 20)
            respondToOptionalAction(false)
            passUntilResolved(maxPasses = 20)

            val check = StackTargetSubmissionCheck()
            val validator =
                ValidatingMessageSink(
                    selection = InvariantSelection.none("The live session already runs the default checks"),
                    stackTargets = check,
                )
            validator.send(allMessages)
            assertSoftly {
                check.submissionsChecked shouldBe 2
                ai.life shouldBe 20
            }
        }

        session(
            "Casualty copy is visible on the stack while choosing its new target",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Cut Your Losses
                humanbattlefield=Grizzly Bears;Island;Island;Island;Island;Island;Island
                humanlibrary=Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest
                ailibrary=Plains;Plains;Plains;Plains;Plains;Plains;Plains;Plains;Plains;Plains;Plains;Plains
                """,
        ) {
            val bearIid = human.battlefield.iid("Grizzly Bears")

            castSpellByName("Cut Your Losses").shouldBeTrue()
            respondToOptionalCost(1)
            val originalPrompt = allMessages.last { it.hasSelectTargetsReq() }
            selectTargets(listOf(OPPONENT_SEAT))
            respondToEffectCost(listOf(bearIid))
            val copyPrompt = allMessages.last { it.hasSelectTargetsReq() }
            val copyObject =
                allMessages
                    .gameStateMessages()
                    .filter { it.gameStateId == copyPrompt.gameStateId }
                    .flatMap { it.gameObjectsList }
                    .single { it.instanceId == copyPrompt.selectTargetsReq.sourceId }

            assertSoftly {
                copyPrompt.selectTargetsReq.sourceId shouldNotBe originalPrompt.selectTargetsReq.sourceId
                copyObject.type shouldBe GameObjectType.Card
                copyObject.zoneId shouldBe ZoneIds.STACK
                copyObject.isCopy.shouldBeTrue()
            }
        }
    })

@Suppress("NoThreadSleepInTests")
private fun waitFor(
    timeoutMs: Long,
    predicate: () -> Boolean,
): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (predicate()) return true
        Thread.sleep(20)
    }
    return predicate()
}

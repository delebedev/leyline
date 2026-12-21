package leyline.mechanics.coinflip

import forge.util.MyRandom
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest
import leyline.testkit.annotation
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.ReferenceType
import java.util.Random

class CoinFlipLifecycleTest :
    SessionTest({
        fun GameStateMessage.annotationTypes(): List<AnnotationType> = annotationsList.flatMap { it.typeList }

        // protocol: CoinFlip.transient, CoinFlip.within-resolution
        session(
            "Tavern Swindler emits coin flip annotation and prompt during resolution",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Tavern Swindler
                humanlibrary=Swamp;Swamp;Swamp
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            val before = messageSnapshot()
            activateAbility("Tavern Swindler").shouldBe(true)
            passUntil(maxPasses = 10) {
                messagesSince(before).any { it.type == GREMessageType.PromptReq && it.prompt.promptId == PromptIds.COIN_FLIP }
            }.shouldBe(true)

            val messages = messagesSince(before)
            val resolutionGsm =
                messages
                    .firstOrNull { message ->
                        message.hasGameStateMessage() &&
                            message.gameStateMessage.annotationsList.any { AnnotationType.CoinFlip in it.typeList }
                    }?.gameStateMessage
                    .shouldNotBeNull()
            val prompt = messages.first { it.type == GREMessageType.PromptReq && it.prompt.promptId == PromptIds.COIN_FLIP }.prompt
            val annotations = resolutionGsm.annotationsList
            val resolutionStart = annotations.annotation(AnnotationType.ResolutionStart)
            val coinFlip = annotations.annotation(AnnotationType.CoinFlip)
            val resolutionComplete = annotations.annotation(AnnotationType.ResolutionComplete)
            val abilityDeleted = annotations.annotation(AnnotationType.AbilityInstanceDeleted)
            val types = annotations.map { it.typeList.first() }
            val lifeDeltas =
                messages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.annotationsList }
                    .filter { AnnotationType.ModifiedLife in it.typeList }
                    .map { it.detailInt(DetailKeys.LIFE) }

            withClue("annotations=${resolutionGsm.annotationTypes()}") {
                assertSoftly {
                    types.indexOf(AnnotationType.ResolutionStart) shouldBeLessThan types.indexOf(AnnotationType.CoinFlip)
                    types.indexOf(AnnotationType.CoinFlip) shouldBeLessThan types.indexOf(AnnotationType.ResolutionComplete)
                    types.indexOf(AnnotationType.ResolutionComplete) shouldBeLessThan types.indexOf(AnnotationType.AbilityInstanceDeleted)
                    coinFlip.affectorId shouldBe resolutionStart.affectorId
                    resolutionComplete.affectorId shouldBe resolutionStart.affectorId
                    abilityDeleted.affectedIdsList shouldContain resolutionStart.affectorId
                    coinFlip.affectedIdsList shouldBe listOf(1)
                    lifeDeltas shouldContain -3
                    // A won flip gains 6 life; the result code is 1 for a won flip and 2 for a lost one.
                    coinFlip.detailInt(DetailKeys.COIN_FLIP_RESULT) shouldBe if (6 in lifeDeltas) 1 else 2
                }
            }

            assertSoftly {
                prompt.getParameters(0).parameterName shouldBe "PlayerId"
                prompt.getParameters(0).reference.type shouldBe ReferenceType.PlayerSeatId
                prompt.getParameters(0).reference.id shouldBe 1
                prompt.getParameters(1).parameterName shouldBe "CoinFlipResult"
                prompt.getParameters(1).reference.type shouldBe ReferenceType.LocalizationId
            }
        }

        // protocol: CoinFlip.result-code
        session(
            "a lost Tavern Swindler flip emits CoinFlipResult 2 and gains no life",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Tavern Swindler
                humanlibrary=Swamp;Swamp;Swamp
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            // Reseed the match's random stream so its next draws all come up tails: the flip is lost.
            val tails = generateSequence(0L) { it + 1 }.first { seed -> Random(seed).let { r -> (1..16).all { r.nextInt() >= 0 } } }
            checkNotNull(MyRandom.lastSet()).setSeed(tails)
            val before = messageSnapshot()
            activateAbility("Tavern Swindler").shouldBe(true)
            passUntil(maxPasses = 10) {
                messagesSince(before).any { it.type == GREMessageType.PromptReq && it.prompt.promptId == PromptIds.COIN_FLIP }
            }.shouldBe(true)

            val annotations =
                messagesSince(before)
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.annotationsList }
            val coinFlip = annotations.single { AnnotationType.CoinFlip in it.typeList }
            assertSoftly {
                coinFlip.detailInt(DetailKeys.COIN_FLIP_RESULT) shouldBe 2
                annotations.filter { AnnotationType.ModifiedLife in it.typeList }.map { it.detailInt(DetailKeys.LIFE) } shouldBe listOf(-3)
            }
        }
    })

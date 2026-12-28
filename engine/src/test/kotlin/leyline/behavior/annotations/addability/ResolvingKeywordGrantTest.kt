package leyline.behavior.annotations.addability

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.game.codes.KeywordGrpIds
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.annotationsOfType
import leyline.testkit.detailInt
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

class ResolvingKeywordGrantTest :
    SessionTest({
        for (recipient in listOf("Oreskos Swiftclaw", "Grizzly Bears")) {
            session(
                "petrifying $recipient grants defender until it leaves the battlefield",
                puzzle = defenderGrantBoard(recipient),
                fullControl = true,
            ) {
                val source = human.battlefield.iid("Xathrid Gorgon")
                val target = ai.battlefield.iid(recipient)
                val hawk = human.battlefield.iid("Healer's Hawk")
                val defender = KeywordGrpIds.rowOf("Defender")
                val printed = accumulator.objects.getValue(target).uniqueAbilitiesList
                val unrelated = accumulator.objects.getValue(hawk).uniqueAbilitiesList
                printed.map { it.grpId } shouldNotContain defender

                activateAbility("Xathrid Gorgon") shouldBe true
                selectTargets(listOf(target))
                passUntil(maxPasses = 6) { game().stack.isEmpty } shouldBe true
                ai.battlefield.card(recipient).hasKeyword("Defender") shouldBe true

                val defenderRows = accumulator.objects.getValue(target).uniqueAbilitiesList
                val slot = defenderRows.singleOrNull { it.grpId == defender }
                val grants =
                    bridge.projectionStateSnapshot().persistentAnnotations.activeAnnotations.values.filter {
                        AnnotationType.AddAbility_af5a in it.typeList && target in it.affectedIdsList
                    }
                assertSoftly {
                    defenderRows.map { it.grpId } shouldContain defender
                    defenderRows.filterNot { it.grpId == defender } shouldBe printed
                    accumulator.objects.getValue(hawk).uniqueAbilitiesList shouldBe unrelated
                    grants.map { it.affectorId } shouldBe listOf(source)
                    grants.map { it.detailInt(DetailKeys.UNIQUE_ABILITY_ID) } shouldBe listOf(slot?.id)
                }
                val grant = grants.single()
                val effectId = grant.detailInt(DetailKeys.EFFECT_ID)

                castSpellByName("Boomerang") shouldBe true
                selectTargets(listOf(source))
                passUntil(maxPasses = 6) { game().stack.isEmpty } shouldBe true
                assertSoftly {
                    bridge.projectionStateSnapshot().persistentAnnotations.activeAnnotations[grant.id] shouldBe grant
                    ai.battlefield.card(recipient).hasKeyword("Defender") shouldBe true
                }

                val removal =
                    after {
                        castSpellByName("Boomerang") shouldBe true
                        selectTargets(listOf(target))
                        passUntil(maxPasses = 6) { game().stack.isEmpty } shouldBe true
                    }
                assertSoftly {
                    removal.messages
                        .annotationsOfType(AnnotationType.LayeredEffectDestroyed)
                        .flatMap { it.affectedIdsList } shouldContain effectId
                    removal.messages
                        .gameStateMessages()
                        .flatMap { it.diffDeletedPersistentAnnotationIdsList } shouldContain grant.id
                    bridge.projectionStateSnapshot().persistentAnnotations.activeAnnotations[grant.id] shouldBe null
                }
            }
        }
    })

private fun defenderGrantBoard(recipient: String) =
    """
    [metadata]
    Name:Petrification grant
    Goal:Survive
    Turns:4
    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    removesummoningsickness=true
    humanbattlefield=Xathrid Gorgon;Healer's Hawk
    aibattlefield=$recipient
    humanhand=Boomerang;Boomerang
    humanpersistentmana=B U U U U U U
    humanlibrary=Island
    ailibrary=Plains
    """.trimIndent()

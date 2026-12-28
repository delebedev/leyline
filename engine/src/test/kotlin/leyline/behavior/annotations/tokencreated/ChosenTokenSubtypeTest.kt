package leyline.behavior.annotations.tokencreated

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.game.bundle.BundleBuilder
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.annotationsOfType
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CardColor
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.SubType
import wotc.mtgo.gre.external.messaging.Messages.Visibility

class ChosenTokenSubtypeTest :
    SessionTest({
        val cases =
            listOf(
                TokenMaker("Volrath's Laboratory", "volraths_laboratory", SubType.Advisor),
                TokenMaker("Volrath's Laboratory", "volraths_laboratory", SubType.Bear),
                TokenMaker("Riptide Replicator", "riptide_replicator", SubType.Bear, "|Counters:CHARGE=2"),
            )
        for (maker in cases) {
            session(
                "${maker.card} publishes the chosen ${maker.subtype} subtype in a Diff and Full",
                puzzle = maker.board(),
                fullControl = true,
            ) {
                val sourceIid = human.battlefield.iid(maker.card)
                val sourceGrpId = accumulator.objects.getValue(sourceIid).grpId
                val birth =
                    after {
                        activateAbility(maker.card) shouldBe true
                        passUntil(maxPasses = 6) { game().stack.isEmpty } shouldBe true
                    }
                val token = game().getCardsIn(ZoneType.Battlefield).single { it.isToken && it.controller == human }
                token.type.hasSubtype(maker.subtype.name) shouldBe true
                val tokenIid = bridge.instanceId(token)
                val creation = birth.messages.annotationsOfType(AnnotationType.TokenCreated).single()
                val delivered =
                    birth.messages
                        .gameStateMessages()
                        .flatMap { it.gameObjectsList }
                        .last { it.instanceId == tokenIid }
                val fresh =
                    BundleBuilder(bridge, "chosen-token-type", 1)
                        .prepareFullState(game(), 1000)
                        .result.gsm.gameObjectsList
                        .single { it.instanceId == tokenIid }

                // protocol: Token.created
                assertSoftly {
                    creation.affectedIdsList shouldBe listOf(tokenIid)
                    fresh.grpId shouldBe delivered.grpId
                    for (objectInfo in listOf(delivered, fresh)) {
                        objectInfo.type shouldBe GameObjectType.Token
                        objectInfo.visibility shouldBe Visibility.Public
                        objectInfo.zoneId shouldBe ZoneIds.BATTLEFIELD
                        objectInfo.subtypesList shouldBe listOf(maker.subtype)
                        objectInfo.colorList shouldBe listOf(CardColor.Green_a3b0)
                        objectInfo.power.value shouldBe 2
                        objectInfo.toughness.value shouldBe 2
                        objectInfo.objectSourceGrpId shouldBe sourceGrpId
                        objectInfo.parentId shouldBe creation.affectorId
                        bridge.cardRepository.findTokenScript(objectInfo.grpId) shouldBe maker.script
                    }
                }
            }
        }
    })

private data class TokenMaker(
    val card: String,
    val script: String,
    val subtype: SubType,
    val setup: String = "",
) {
    fun board() =
        """
        [metadata]
        Name:Chosen token type
        Goal:Survive
        Turns:2
        [state]
        ActivePlayer=Human
        ActivePhase=Main1
        HumanLife=20
        AILife=20
        humanbattlefield=$card|ChosenColor:Green|ChosenType:$subtype$setup
        humanpersistentmana=G G G G G
        humanlibrary=Forest
        ailibrary=Plains
        """.trimIndent()
}

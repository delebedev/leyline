package leyline.session.actions

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.game.codes.KeywordGrpIds
import leyline.game.data.KeywordAbilityIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.allActions
import leyline.testkit.allAnnotations
import leyline.testkit.detailInt
import leyline.testkit.gameStateMessages
import leyline.testkit.performAction
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameStateType

class GrantedAbilityInteractionTest :
    SessionTest({
        // protocol: AddAbility.unique-ability-slot
        session(
            "a suppressed haste grant disappears and restores its slot without ending the effect",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Grizzly Bears;Runeclaw Bear;Fervor;Island;Plains;Plains;Plains;Plains;Forest;Mountain;Mountain
                humanhand=Witness Protection;Revoke Existence;Revoke Existence;Fires of Yavimaya
                humanlibrary=Island;Island
                ailibrary=Island;Island
                """.trimIndent(),
            fullControl = true,
        ) {
            val first = human.battlefield.iid("Grizzly Bears")
            val second = human.battlefield.iid("Runeclaw Bear")
            val haste = KeywordAbilityIds.HASTE
            val firstGrant = grantsOn(first, haste).single()
            val secondGrant = grantsOn(second, haste).single()
            val firstSlot = firstGrant.detailInt(DetailKeys.UNIQUE_ABILITY_ID)
            val effectId = firstGrant.detailInt(DetailKeys.EFFECT_ID)
            assertSoftly {
                abilitySlots(first, haste) shouldBe setOf(firstSlot)
                abilitySlots(second, haste) shouldBe setOf(secondGrant.detailInt(DetailKeys.UNIQUE_ABILITY_ID))
            }

            val beforeSuppression = allMessages.size
            castAt("Witness Protection", first)
            val suppression = allMessages.drop(beforeSuppression)
            assertSoftly {
                abilitySlots(first, haste) shouldBe emptySet()
                grantsOn(first, haste) shouldBe emptyList()
                suppression.gameStateMessages().flatMap { it.diffDeletedPersistentAnnotationIdsList } shouldContain firstGrant.id
                suppression.allAnnotations().any {
                    AnnotationType.LayeredEffectDestroyed in it.typeList && effectId in it.affectedIdsList
                } shouldBe false
                grantsOn(second, haste) shouldBe listOf(secondGrant)
                abilitySlots(second, haste) shouldBe setOf(secondGrant.detailInt(DetailKeys.UNIQUE_ABILITY_ID))
            }

            castAt("Revoke Existence", human.battlefield.iid("Witness Protection"))
            assertSoftly {
                abilitySlots(first, haste) shouldBe setOf(firstSlot)
                grantsOn(first, haste).single().detailInt(DetailKeys.UNIQUE_ABILITY_ID) shouldBe firstSlot
                grantsOn(second, haste) shouldBe listOf(secondGrant)
            }

            resolveSpell("Fires of Yavimaya") shouldBe true
            val fires = human.battlefield.iid("Fires of Yavimaya")
            val continuingGrant = grantsOn(first, haste).single { it.affectorId == fires }
            val continuingSlot = continuingGrant.detailInt(DetailKeys.UNIQUE_ABILITY_ID)
            abilitySlots(first, haste) shouldBe setOf(firstSlot, continuingSlot)
            castAt("Revoke Existence", human.battlefield.iid("Fervor"))
            assertSoftly {
                abilitySlots(first, haste) shouldBe setOf(continuingSlot)
                grantsOn(first, haste) shouldBe listOf(continuingGrant)
            }
        }

        session(
            "turning a creature into a frog hides both keyword slots granted by a resolving spell",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Grizzly Bears;Swamp;Swamp;Island;Island
                humanhand=Battle-Rage Blessing;Turn to Frog
                humanlibrary=Island;Island
                ailibrary=Island;Island
                """.trimIndent(),
            fullControl = true,
        ) {
            val bear = human.battlefield.iid("Grizzly Bears")
            val keywords = listOf(KeywordGrpIds.rowOf("Deathtouch"), KeywordGrpIds.rowOf("Indestructible"))
            castAt("Battle-Rage Blessing", bear)
            val grants = keywords.associateWith { grantsOn(bear, it).single() }
            for ((grpId, grant) in grants) {
                abilitySlots(bear, grpId) shouldBe setOf(grant.detailInt(DetailKeys.UNIQUE_ABILITY_ID))
            }
            val beforeSuppression = allMessages.size
            castAt("Turn to Frog", bear)
            val suppression = allMessages.drop(beforeSuppression).allAnnotations()
            assertSoftly {
                for ((grpId, grant) in grants) {
                    abilitySlots(bear, grpId) shouldBe emptySet()
                    grantsOn(bear, grpId) shouldBe emptyList()
                    suppression.any {
                        AnnotationType.LayeredEffectDestroyed in it.typeList && grant.detailInt(DetailKeys.EFFECT_ID) in it.affectedIdsList
                    } shouldBe false
                }
            }
        }

        for (topCard in listOf("Forest", "Serra Angel")) {
            session(
                "a selected public grant on manifested $topCard executes its exact offered action",
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Thousand-Year Elixir;Plains;Plains;Forest;Forest;Forest;Forest
                    humanhand=Soul Summons;Presence of Gond;Ornithopter
                    humanlibrary=$topCard;Island;Island;Island
                    ailibrary=Island;Island;Island;Island
                    """.trimIndent(),
            ) {
                castSpellByName("Soul Summons") shouldBe true
                passUntil(maxPasses = 10) { human.getZone(ZoneType.Battlefield).cards.any { it.isFaceDown } } shouldBe true
                val recipient = human.getZone(ZoneType.Battlefield).cards.single { it.isFaceDown }
                val iid = bridge.instanceId(recipient)
                castSpellByName("Presence of Gond") shouldBe true
                passUntil(maxPasses = 5) { allMessages.any { it.hasSelectTargetsReq() } } shouldBe true
                selectTargets(listOf(iid))
                passUntil(maxPasses = 10) { human.isCardInPlay("Presence of Gond") } shouldBe true
                val offered = allMessages.allActions().last { it.actionType == ActionType.Activate_add3 && it.instanceId == iid }
                val row =
                    accumulator.objects
                        .getValue(iid)
                        .uniqueAbilitiesList
                        .single { it.grpId == offered.abilityGrpId }
                assertSoftly {
                    row.id shouldBe offered.uniqueAbilityId
                    recipient.isFaceDown shouldBe true
                    human.getZone(ZoneType.Battlefield).cards.count { it.isToken } shouldBe 0
                }
                send(submitWithGsId(performAction(offered)))
                drainSink()
                assertSoftly {
                    passUntil(maxPasses = 10) { human.getZone(ZoneType.Battlefield).cards.any { it.isToken } } shouldBe true
                    recipient.isTapped shouldBe true
                    human.getZone(ZoneType.Battlefield).cards.count { it.isToken } shouldBe 1
                    recipient.isFaceDown shouldBe true
                }
                assertSoftly {
                    castSpellByName("Ornithopter") shouldBe true
                    passUntil(maxPasses = 10) { human.isCardInPlay("Ornithopter") } shouldBe true
                }
            }
        }
    })

private fun MatchFlowHarness.castAt(
    spell: String,
    target: Int,
) {
    castSpellByName(spell) shouldBe true
    selectTargets(listOf(target))
    passUntilResolved()
}

private fun MatchFlowHarness.abilitySlots(
    iid: Int,
    grpId: Int,
): Set<Int> =
    accumulator.objects
        .getValue(iid)
        .uniqueAbilitiesList
        .filter { it.grpId == grpId }
        .mapTo(mutableSetOf()) { it.id }

private fun MatchFlowHarness.grantsOn(
    iid: Int,
    grpId: Int,
): List<AnnotationInfo> {
    val rows = mutableMapOf<Int, AnnotationInfo>()
    for (gsm in allMessages.gameStateMessages()) {
        if (gsm.type == GameStateType.Full) rows.clear()
        gsm.diffDeletedPersistentAnnotationIdsList.forEach(rows::remove)
        gsm.persistentAnnotationsList.forEach { rows[it.id] = it }
    }
    return rows.values.filter { row ->
        AnnotationType.AddAbility_af5a in row.typeList &&
            iid in row.affectedIdsList &&
            row.detailsList.any { it.key == DetailKeys.GRPID && grpId in it.valueInt32List }
    }
}

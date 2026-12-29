package leyline.session.stack

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.bridge.types.ForgeCardId
import leyline.game.codes.DetailKeys
import leyline.game.state.GrantedAbilityIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import io.kotest.matchers.string.shouldContain as shouldContainText

private const val KOH = "Koh, the Face Stealer"
private const val GISA = "Gisa, the Hellraiser"
private const val CRIME = "Whenever you commit a crime"
private const val WARD = "Ward"
private const val WARDEN = "Whenever another creature enters"
private const val ATTACK = "Whenever this creature attacks, create a Treasure"
private const val DIES = "When this creature dies, return it"

/** Triggers, statics and replacements an effect gives a permanent are listed on it for as long as the effect lasts. */
class GrantedTraitRowTest :
    SessionTest({
        session(
            "Koh lists the triggers of the only card exiled with it",
            puzzle = board("humanbattlefield=$KOH|Id:1;Swamp", "humanexile=$GISA|ExiledWith:1"),
            fullControl = true,
        ) {
            chooseCardWithKoh()
            val koh = human.battlefield.iid(KOH)
            val gisa = accumulator.objects.getValue(human.exile.iid(GISA))
            assertSoftly {
                human.life shouldBe 19
                grantedTexts(KOH).map { it.substringBefore(',').substringBefore('—') } shouldContainExactlyInAnyOrder listOf(WARD, CRIME)
                // protocol: AddAbility.copied-ability-origin
                // The abilities are the chosen card's own, so they keep its rows.
                grantRows(KOH).map { it.grpId } shouldContainExactlyInAnyOrder
                    gisa.uniqueAbilitiesList.map { it.grpId }.filterNot { "Skeletons" in text(it) }
                for (row in grantRows(KOH)) {
                    val annotation = grantAnnotation(koh, row.grpId)
                    annotation.affectorId shouldBe koh
                    annotation.detailInt(DetailKeys.ORIGINAL_ABILITY_OBJECT_ZCID) shouldBe gisa.instanceId
                    annotation.detailInt(DetailKeys.UNIQUE_ABILITY_ID) shouldBe row.id
                }
            }
        }

        session(
            "choosing another card with Koh replaces the abilities it lists",
            puzzle = board("humanbattlefield=$KOH|Id:1;Swamp", "humanexile=$GISA|ExiledWith:1;Soul Warden|ExiledWith:1"),
            fullControl = true,
        ) {
            chooseCardWithKoh("Soul Warden")
            grantedTexts(KOH).single().startsWith(WARDEN).shouldBeTrue()
            chooseCardWithKoh(GISA)
            assertSoftly {
                human.life shouldBe 18
                grantedTexts(KOH) shouldHaveSize 2
                grantedTexts(KOH).filter { it.startsWith(WARDEN) }.shouldBeEmpty()
            }
        }

        for ((name, printed) in mapOf("Spell Queller" to "leaves the battlefield", "Primeval Titan" to "enters")) {
            session(
                "Koh lists the one triggered ability a player reads on $name",
                puzzle = board("humanbattlefield=$KOH|Id:1;Swamp", "humanexile=$name|ExiledWith:1"),
                fullControl = true,
            ) {
                chooseCardWithKoh()
                grantedTexts(KOH).filter { printed in it } shouldHaveSize 1
                grantedTexts(KOH).filter { "Mode$" in it }.shouldBeEmpty()
            }
        }

        session(
            "Equipment lists its trigger on the creature and names the attack trigger by the same row",
            puzzle = board("humanbattlefield=Grizzly Bears|Id:1;Diamond Pick-Axe|AttachedTo:1;Mountain"),
            fullControl = true,
        ) {
            val bears = human.battlefield.iid("Grizzly Bears")
            val row = grantRows("Grizzly Bears").single()
            assertSoftly {
                text(row.grpId).startsWith(ATTACK).shouldBeTrue()
                grantAnnotation(bears, row.grpId).affectorId shouldBe human.battlefield.iid("Diamond Pick-Axe")
            }
            advanceToCombat()
            declareAttackers(listOf(bears))
            accumulator.objects.values
                .filter { it.type == GameObjectType.Ability }
                .map { it.grpId } shouldContain row.grpId
        }

        session(
            "a copy of a permanent is the source of the abilities it gives",
            puzzle =
                board(
                    "humanbattlefield=Muscle Sliver;Mountain;Island;Island;Island;Island",
                    "humanhand=Clone",
                    "aibattlefield=Thorncaster Sliver",
                ),
            fullControl = true,
        ) {
            castSpellByName("Clone")
            passUntil(maxPasses = 4) { allMessages.last().hasOptionalActionMessage() }
            respondToOptionalAction(accept = true)
            respondToSelectN(listOf(ai.battlefield.iid("Thorncaster Sliver")))
            passUntil(maxPasses = 4) { game().stack.isEmpty }
            val muscle = human.battlefield.iid("Muscle Sliver")
            val clone = human.battlefield.iid("Thorncaster Sliver")
            val row = grantRows(muscle).single { "attacks" in text(it.grpId) }.grpId
            grantAnnotation(muscle, row).affectorId shouldBe clone
        }

        session(
            "a granted ability speaks of the creature that has it and names the card that gave it",
            puzzle = board("humanbattlefield=Grizzly Bears|Id:1;Trickster's Talisman|AttachedTo:1"),
        ) {
            val text = grantedTexts("Grizzly Bears").single()
            text.substringBefore(',') shouldBe "Whenever this permanent deals combat damage to a player"
            text shouldContainText "sacrifice Trickster's Talisman"
        }

        session(
            "a trigger given until end of turn is listed until the turn ends",
            turns = 4,
            puzzle = board("humanbattlefield=Grizzly Bears;Swamp;Swamp", "humanhand=Fake Your Own Death"),
        ) {
            castSpellByName("Fake Your Own Death")
            selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
            passUntil(maxPasses = 6) { game().stack.isEmpty }.shouldBeTrue()
            grantedTexts("Grizzly Bears").single().startsWith(DIES).shouldBeTrue()
            passUntilTurn(2)
            grantedTexts("Grizzly Bears").shouldBeEmpty()
        }

        session(
            "a split card's half lists the trigger it gave after the card has left the stack",
            puzzle = board("humanbattlefield=Grizzly Bears;Forest;Forest", "humanhand=Driven // Despair"),
        ) {
            submitAction(accumulator.actions!!.actionsList.first { it.actionType == ActionType.Cast })
            passUntil(maxPasses = 6) { game().stack.isEmpty }.shouldBeTrue()
            grantedTexts("Grizzly Bears").map { it.take(42) } shouldBe listOf("Whenever this creature deals combat damage")
        }

        session(
            "Slivers list the attack trigger, static and replacement that Slivers give them",
            puzzle =
                board(
                    "humanbattlefield=Thorncaster Sliver;Sedge Sliver;Pulmonic Sliver;Muscle Sliver;Muscle Sliver;Grizzly Bears;Mountain",
                ),
            fullControl = true,
        ) {
            val slivers = human.getCardsIn(ZoneType.Battlefield).filter { it.type.hasSubtype("Sliver") }
            val listed =
                slivers.map { sliver ->
                    grantRows(bridge.getOrAllocInstanceId(ForgeCardId(sliver.id)).value)
                        .map { text(it.grpId).take(28) }
                        .sorted()
                }
            assertSoftly {
                slivers shouldHaveSize 5
                listed.distinct().single() shouldContainExactly
                    listOf(
                        "If this permanent would die,",
                        "Regenerate this permanent.",
                        "This permanent gets +1/+1 as",
                        "Whenever this creature attac",
                    )
                grantRows("Grizzly Bears").shouldBeEmpty()
            }
        }
    })

private fun board(vararg zones: String) =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanlibrary=Swamp;Swamp;Swamp
    ailibrary=Island;Island;Island
    """.trimIndent() +
        zones.joinToString("") {
            "\n$it"
        }

private fun MatchFlowHarness.chooseCardWithKoh(chosen: String? = null) {
    val koh = human.battlefield.iid(KOH)
    val pay = accumulator.actions!!.actionsList.first { it.actionType == ActionType.Activate_add3 && it.instanceId == koh }
    submitAction(pay)
    if (chosen == null) {
        passUntil(maxPasses = 6) { game().stack.isEmpty }.shouldBeTrue()
    } else {
        passPriority()
        respondToSelectN(listOf(human.exile.iid(chosen)))
    }
}

private fun MatchFlowHarness.grantRows(card: String) = grantRows(human.battlefield.iid(card))

/** The ability rows on [iid] that a grant put there, leaving out keywords. */
private fun MatchFlowHarness.grantRows(iid: Int) =
    accumulator.objects
        .getValue(iid)
        .uniqueAbilitiesList
        .filter { it.id >= GrantedAbilityIds.FIRST_GRANTED_ID }

private fun MatchFlowHarness.grantedTexts(card: String): List<String> = grantRows(card).map { text(it.grpId) }

private fun MatchFlowHarness.text(row: Int): String =
    bridge.cardRepository
        .findAbilityLocalization(row)
        ?.text
        .orEmpty()

private fun MatchFlowHarness.grantAnnotation(
    recipient: Int,
    row: Int,
): AnnotationInfo =
    allMessages
        .flatMap { it.gameStateMessage.persistentAnnotationsList }
        .last { AnnotationType.AddAbility_af5a in it.typeList && recipient in it.affectedIdsList && it.detailInt(DetailKeys.GRPID) == row }

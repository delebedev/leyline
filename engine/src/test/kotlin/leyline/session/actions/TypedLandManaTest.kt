package leyline.session.actions

import forge.card.MagicColor
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.allGameObjects
import wotc.mtgo.gre.external.messaging.Messages.ActionType

// protocol: Activate_Mana.offer-identity, Activate_Mana.occurrence-row
class TypedLandManaTest :
    SessionTest({
        for ((land, other) in listOf("Lush Portico" to (1005 to MagicColor.GREEN), "Radiant Summit" to (1004 to MagicColor.RED))) {
            val colors = mapOf(1001 to MagicColor.WHITE, other)
            for ((definition, color) in colors) {
                session(
                    "$land offers a distinct mana action for $definition and produces its color",
                    fullControl = true,
                    puzzle =
                        """
                        ActivePlayer=Human
                        ActivePhase=Main1
                        HumanLife=20
                        AILife=20
                        humanbattlefield=$land
                        humanlibrary=Plains;Plains;Plains
                        ailibrary=Mountain;Mountain;Mountain
                        """.trimIndent(),
                ) {
                    val iid = human.battlefield.iid(land)
                    val source = allMessages.allGameObjects().last { it.instanceId == iid }
                    val offers =
                        allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.filter {
                            it.instanceId == iid && it.actionType == ActionType.ActivateMana
                        }
                    offers.map { it.abilityGrpId }.sorted() shouldBe colors.keys.sorted()
                    val ledger = bridge.abilityIdentities.ledger
                    ledger.absentByReason().keys shouldContain "activated/type-derived-mana"
                    ledger.missedByReason().keys shouldNotContain "activated/no-occurrence"
                    val choice = offers.single { it.abilityGrpId == definition }
                    if (choice.uniqueAbilityId != 0) {
                        source.uniqueAbilitiesList.single { it.id == choice.uniqueAbilityId }.grpId shouldBe definition
                    }
                    check(activateMana(land, abilityIndex = offers.indexOf(choice)))
                    human.manaPool.getAmountOfColor(color) shouldBe 1
                }
            }
        }
    })

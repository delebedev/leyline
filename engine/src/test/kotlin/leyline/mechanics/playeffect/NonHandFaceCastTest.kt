package leyline.mechanics.playeffect

import forge.card.CardStateName
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.haveManaCost
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.ActionType

private const val ROOM = "Dazzling Theater // Prop Room"
private const val DRAGON = "Riling Dawnbreaker"
private const val EXILE_PERMISSION = "Yawgmoth's Testament"

private fun position(
    zone: ZoneType,
    card: String,
    permission: Boolean = true,
    enoughWhiteMana: Boolean = true,
): String {
    val grant =
        when {
            !permission -> ""
            zone == ZoneType.Library -> ";Future Sight"
            zone == ZoneType.Graveyard -> ";Yawgmoth's Agenda"
            else -> ""
        }
    return """
        ActivePlayer=Human
        ActivePhase=Main1
        HumanLife=20
        AILife=20
        humanhand=Ornithopter${if (permission && zone == ZoneType.Exile) ";$EXILE_PERMISSION" else ""}
        humanbattlefield=Swamp;Swamp;Swamp${if (enoughWhiteMana) ";Plains;Plains;Plains;Plains;Plains" else ""}$grant
        humanlibrary=${if (zone == ZoneType.Library) "$card;" else ""}Forest;Forest;Forest;Forest;Forest;Forest
        ${if (zone != ZoneType.Library) "human${zone.name.lowercase()}=$card" else ""}
        ailibrary=Forest;Forest;Forest
        """.trimIndent()
}

private fun MatchFlowHarness.faceOffers(
    zone: ZoneType,
    card: String,
) = instanceIdOf(card, zone = zone).let { iid ->
    allMessages
        .last { it.hasActionsAvailableReq() }
        .actionsAvailableReq.actionsList
        .filter { it.instanceId == iid }
}

class NonHandFaceCastTest :
    SessionTest({
        for (zone in listOf(ZoneType.Library, ZoneType.Graveyard, ZoneType.Exile)) {
            for (left in listOf(true, false)) {
                val face = if (left) "Dazzling Theater" else "Prop Room"
                session("the $face offer casts and unlocks only that door from $zone", puzzle = position(zone, ROOM)) {
                    if (zone == ZoneType.Exile) resolveSpell(EXILE_PERMISSION) shouldBe true
                    val offers = faceOffers(zone, ROOM)
                    offers.map { it.actionType }.shouldContainExactlyInAnyOrder(ActionType.CastLeftRoom, ActionType.CastRightRoom)
                    val action = offers.single { it.actionType == if (left) ActionType.CastLeftRoom else ActionType.CastRightRoom }
                    // protocol: Rooms.door-discriminator, Rooms.request-face
                    assertSoftly {
                        action should haveManaCost(generic = if (left) 3 else 2, white = 1)
                        action.grpId shouldBe bridge.cardRepository.findGrpIdByNameAnyFace(face)
                        action.facetId shouldBe action.instanceId
                        action.sourceId shouldBe 0
                        action.abilityGrpId shouldBe 0
                        action.alternativeGrpId shouldBe 0
                    }
                    submitAction(action)
                    passUntilResolved()
                    human.battlefield.card(face).unlockedRooms shouldBe
                        setOf(if (left) CardStateName.LeftSplit else CardStateName.RightSplit)
                }
            }
            for (omen in listOf(true, false)) {
                val face = if (omen) "Signaling Roar" else DRAGON
                session("the $face offer resolves as that face from $zone", puzzle = position(zone, DRAGON)) {
                    if (zone == ZoneType.Exile) resolveSpell(EXILE_PERMISSION) shouldBe true
                    val offers = faceOffers(zone, DRAGON)
                    offers.map { it.actionType }.shouldContainExactlyInAnyOrder(ActionType.Cast, ActionType.CastOmen)
                    val action = offers.single { it.actionType == if (omen) ActionType.CastOmen else ActionType.Cast }
                    action should haveManaCost(generic = if (omen) 1 else 4, white = 1)
                    if (omen) {
                        // protocol: CastOmen.parent-instance, CastOmen.request-face, CastOmen.no-alternative-grpid
                        assertSoftly {
                            action.grpId shouldBe bridge.cardRepository.findGrpIdByNameAnyFace(face)
                            action.facetId shouldBe action.instanceId
                            action.sourceId shouldBe 0
                            action.abilityGrpId shouldBe 0
                            action.alternativeGrpId shouldBe 0
                        }
                    }
                    submitAction(action)
                    passUntilResolved()
                    if (omen) {
                        if (zone != ZoneType.Library) {
                            // The zone grant and Omen can both replace the move off the stack.
                            val replacement = lastSelectNReq()
                            val omenReplacement = replacement.prompt.parametersList.indexOfFirst { it.stringValue.endsWith(" - Omen") }
                            respondToSelectN(listOf(replacement.getIds(omenReplacement)))
                            passUntilResolved()
                        }
                        assertSoftly {
                            human.library.card(DRAGON).name shouldBe DRAGON
                            human.battlefield.card("Soldier Token").isToken shouldBe true
                        }
                    } else {
                        human.battlefield.card(DRAGON).name shouldBe DRAGON
                    }
                }
            }
            for (card in listOf(ROOM, DRAGON)) {
                session("$card needs a permission to cast from $zone", puzzle = position(zone, card, permission = false)) {
                    faceOffers(zone, card).shouldBeEmpty()
                }
                session("$card needs payable mana to cast from $zone", puzzle = position(zone, card, enoughWhiteMana = false)) {
                    if (zone == ZoneType.Exile) resolveSpell(EXILE_PERMISSION) shouldBe true
                    faceOffers(zone, card).shouldBeEmpty()
                }
            }
        }
    })

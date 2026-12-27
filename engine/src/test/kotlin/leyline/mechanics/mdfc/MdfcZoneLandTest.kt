package leyline.mechanics.mdfc

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.ActionType

private enum class LandSource(
    val zone: ZoneType,
    val permission: String = "",
) {
    Hand(ZoneType.Hand),
    Library(ZoneType.Library, "Future Sight"),
    Graveyard(ZoneType.Graveyard, "Crucible of Worlds"),
    Exile(ZoneType.Exile, "Yawgmoth's Testament"),
}

private fun LandSource.position(
    card: String = "Darkbore Pathway",
    grant: Boolean = true,
    spent: Boolean = false,
): String {
    val hand =
        when {
            this == LandSource.Hand -> ";$card"
            this == LandSource.Exile && grant -> ";$permission"
            else -> ""
        }
    return """
        ActivePlayer=Human
        ActivePhase=Main1
        HumanLife=20
        AILife=20
        humanlandsplayed=${if (spent) 1 else 0}
        humanhand=Ornithopter$hand
        humanbattlefield=Swamp;Swamp;Swamp${if (this in setOf(LandSource.Library, LandSource.Graveyard) && grant) ";$permission" else ""}
        humanlibrary=${if (this == LandSource.Library) "$card;" else ""}Forest;Forest;Forest
        ${if (this in setOf(LandSource.Graveyard, LandSource.Exile)) "human${zone.name.lowercase()}=$card" else ""}
        ailibrary=Forest;Forest;Forest
        """.trimIndent()
}

private fun MatchFlowHarness.landOffers(
    source: LandSource,
    card: String = "Darkbore Pathway",
) = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.filter {
    it.instanceId == instanceIdOf(card, zone = source.zone) &&
        it.actionType in setOf(ActionType.Play_add3, ActionType.PlayMdfc)
}

class MdfcZoneLandTest :
    SessionTest({
        for (source in LandSource.entries) {
            for ((type, face) in listOf(ActionType.Play_add3 to "Darkbore Pathway", ActionType.PlayMdfc to "Slitherbore Pathway")) {
                session("the $face offer plays that face from ${source.zone}", puzzle = source.position(), forgeCatalog = true) {
                    if (source == LandSource.Exile) resolveSpell(source.permission) shouldBe true
                    val offers = landOffers(source)
                    offers.map { it.actionType }.shouldContainExactlyInAnyOrder(ActionType.Play_add3, ActionType.PlayMdfc)
                    val back = offers.single { it.actionType == ActionType.PlayMdfc }
                    // protocol: MDFC.play-fields, MDFC.request-face
                    assertSoftly {
                        back.grpId shouldBe bridge.cardRepository.findGrpIdByNameAnyFace("Slitherbore Pathway")
                        back.facetId shouldBe back.instanceId
                        back.manaCostCount shouldBe 0
                        back.sourceId shouldBe 0
                        back.abilityGrpId shouldBe 0
                        back.alternativeGrpId shouldBe 0
                        back.alternativeSourceZcid shouldBe 0
                    }
                    // Both choices must work using the same compact reply.
                    val offer = offers.single { it.actionType == type }
                    submitAction(
                        offer
                            .toBuilder()
                            .clearGrpId()
                            .clearFacetId()
                            .build(),
                    )
                    assertSoftly {
                        human.battlefield.card(face).name shouldBe face
                        human.landsPlayedThisTurn shouldBe 1
                    }
                }
            }
            for (spent in if (source == LandSource.Hand) listOf(true) else listOf(false, true)) {
                session(
                    "no modal land play from ${source.zone} ${if (spent) "after the land drop" else "without permission"}",
                    puzzle = source.position(grant = spent, spent = spent),
                    forgeCatalog = true,
                ) {
                    if (source == LandSource.Exile && spent) resolveSpell(source.permission) shouldBe true
                    human.landsPlayedThisTurn shouldBe if (spent) 1 else 0
                    landOffers(source).shouldBeEmpty()
                }
            }
        }

        session(
            "a land-only permission can play a spell-front card's back from the graveyard",
            puzzle = LandSource.Graveyard.position("Kazuul's Fury"),
            forgeCatalog = true,
        ) {
            val offer = landOffers(LandSource.Graveyard, "Kazuul's Fury").single()
            offer.actionType shouldBe ActionType.PlayMdfc
            submitAction(offer)
            human.battlefield.card("Kazuul's Cliffs").name shouldBe "Kazuul's Cliffs"
        }
    })

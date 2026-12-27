package leyline.mechanics.playeffect

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.game.InMemoryCardRepository
import leyline.game.codes.SlotKind
import leyline.game.data.AbilityLocalization
import leyline.game.data.SPELL_EFFECT_ABILITY_CATEGORY
import leyline.game.mapping.PromptIds
import leyline.testkit.FixturePinned
import leyline.testkit.SessionTest
import leyline.testkit.battlefield
import leyline.testkit.detailInt
import leyline.testkit.hand
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

private const val CONTROL_ROW = 424_400
private const val FREE_CAST_ROW = 424_401

private val PUZZLE =
    """
    [metadata]
    Name:Kari Zev's Expertise free cast
    Goal:Survive
    Turns:5
    Difficulty:Easy
    Description:Kari Zev's Expertise lets the player cast Shock from hand without paying its mana cost.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Kari Zev's Expertise;Shock
    humanbattlefield=Mountain;Mountain;Mountain
    humanlibrary=Mountain;Mountain;Mountain;Mountain
    aibattlefield=Grizzly Bears
    ailibrary=Forest;Forest;Forest;Forest
    """.trimIndent()

private val ARCANIST_PUZZLE =
    """
    [metadata]
    Name:Dreadhorde Arcanist free cast
    Goal:Survive
    Turns:5
    Difficulty:Easy
    Description:Dreadhorde Arcanist attacks and offers Shock from the graveyard.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanbattlefield=Dreadhorde Arcanist;Mountain
    humangraveyard=Shock
    humanlibrary=Mountain;Mountain;Mountain;Mountain
    ailibrary=Forest;Forest;Forest;Forest
    """.trimIndent()

private val CRUELCLAW_PUZZLE =
    """
    [metadata]
    Name:The Infamous Cruelclaw paid cast
    Goal:Survive
    Turns:5
    Difficulty:Easy
    Description:The Infamous Cruelclaw exiles Memory Plunder, whose own spell is free, and offers it for a discard.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Mountain
    humanbattlefield=The Infamous Cruelclaw
    humanlibrary=Memory Plunder;Mountain;Mountain;Mountain
    ailibrary=Forest;Forest;Forest;Forest
    """.trimIndent()

private fun leyline.testkit.MatchFlowHarness.pendingFreeCastOffer() =
    allMessages.lastOrNull {
        it.hasActionsAvailableReq() &&
            it.actionsAvailableReq.actionsList.any { action -> action.alternativeGrpId == 149 }
    }

private enum class RevealCast(
    val spell: String,
    val revealed: String,
    val extraPermanent: String = "",
) {
    Storm("Divination", "Concentrate", ";Possibility Storm"),
    Cascade("Shardless Agent", "Grizzly Bears"),
    Discover("Geological Appraiser", "Grizzly Bears"),
}

private fun RevealCast.position(restricted: Boolean) =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=$spell
    humanbattlefield=Island;Island;Forest;Mountain;Mountain$extraPermanent${if (restricted) ";Arcane Laboratory" else ""}
    humanlibrary=$revealed;Forest;Forest;Forest;Forest;Forest;Forest
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

/**
 * A play effect's cast without paying its mana cost is offered as a cast and a pass, as cascade's is (#1503).
 * Pinned so Dreadhorde Arcanist carries its client trigger id; the other sessions use the Forge catalog.
 */
@FixturePinned
class FreeCastOfferTest :
    SessionTest({
        for (effect in RevealCast.entries) {
            session(
                "${effect.name} skips the forbidden free cast and uses its fallback",
                forgeCatalog = true,
                puzzle = effect.position(true),
                fullControl = true,
            ) {
                holdNextOptionalAction()
                resolveSpell(effect.spell) shouldBe true
                // The Discover trigger can remain on the stack after the permanent resolves.
                val settledOrOffered = passUntil(maxPasses = 5) { game().stack.isEmpty || pendingFreeCastOffer() != null }
                assertSoftly {
                    settledOrOffered shouldBe true
                    pendingFreeCastOffer() shouldBe null
                    allMessages.none { it.hasOptionalActionMessage() } shouldBe true
                    game().stack.isEmpty shouldBe true
                    isGameOver() shouldBe false
                }
                if (effect == RevealCast.Discover) {
                    human.hand.card(effect.revealed).name shouldBe effect.revealed
                } else {
                    human.library.card(effect.revealed).name shouldBe effect.revealed
                }
            }

            session(
                "${effect.name} retains Cast and Pass when the free cast is legal",
                forgeCatalog = true,
                puzzle = effect.position(false),
            ) {
                holdNextOptionalAction()
                resolveSpell(effect.spell) shouldBe true
                val actions = checkNotNull(pendingFreeCastOffer()).actionsAvailableReq.actionsList
                actions.map { it.actionType } shouldBe listOf(ActionType.Cast, ActionType.Pass)
                val cast = actions.first()
                assertSoftly {
                    cast.alternativeGrpId shouldBe 149
                    cast.sourceId shouldBeGreaterThan 0
                    cast.alternativeSourceZcid shouldBeGreaterThan 0
                }
                submitAction(cast)
                passUntilResolved()
                if (effect == RevealCast.Storm) {
                    human.graveyard.card(effect.revealed).name shouldBe effect.revealed
                } else {
                    human.battlefield.card(effect.revealed).name shouldBe effect.revealed
                }
            }
        }

        session(
            "Cascade cannot offer an X spell that is forbidden at X = 0",
            forgeCatalog = true,
            puzzle = RevealCast.Cascade.position(false).replace("Grizzly Bears", "Stonecoil Serpent") + "\naibattlefield=Void Winnower",
            fullControl = true,
        ) {
            holdNextOptionalAction()
            resolveSpell(RevealCast.Cascade.spell) shouldBe true
            assertSoftly {
                pendingFreeCastOffer() shouldBe null
                human.library.card("Stonecoil Serpent").name shouldBe "Stonecoil Serpent"
            }
        }

        listOf(true, false).forEach { cast ->
            session(
                "Kari Zev's Expertise offers Shock from hand as a free cast; ${if (cast) "casting" else "passing"} it",
                forgeCatalog = true,
                puzzle = PUZZLE,
            ) {
                holdNextOptionalAction()
                castSpellByName("Kari Zev's Expertise") shouldBe true
                selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
                passUntil(maxPasses = 8) {
                    allMessages.any { it.hasActionsAvailableReq() && it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL }
                } shouldBe
                    true
                val offer = allMessages.last { it.hasActionsAvailableReq() && it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL }
                val actions = offer.actionsAvailableReq.actionsList
                val expertise =
                    bridge.instanceId(
                        bridge
                            .getGame()!!
                            .stack
                            .single()
                            .sourceCard,
                    )
                val shock = human.hand.card("Shock")
                assertSoftly {
                    allMessages.none { it.hasOptionalActionMessage() } shouldBe true
                    offer.allowCancel shouldBe AllowCancel.No_a526
                    actions.map { it.actionType } shouldBe listOf(ActionType.Cast, ActionType.Pass)
                    actions.first().instanceId shouldBe bridge.instanceId(shock)
                    actions.first().alternativeGrpId shouldBe 149
                    actions.first().sourceId shouldBe expertise
                    actions.first().alternativeSourceZcid shouldBe expertise
                    offer.prompt.parametersList.map { it.numberValue } shouldBe listOf(expertise)
                }
                submitAction(actions.first { it.actionType == if (cast) ActionType.Cast else ActionType.Pass })
                if (cast) selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
                passUntil(maxPasses = 12) { bridge.getGame()!!.stack.isEmpty } shouldBe true
                assertSoftly {
                    human.getZone(forge.game.zone.ZoneType.Hand).cards.any { it.name == "Shock" } shouldBe !cast
                    ai.getZone(forge.game.zone.ZoneType.Graveyard).cards.map { it.name } shouldBe
                        if (cast) listOf("Grizzly Bears") else emptyList()
                    isGameOver() shouldBe false
                }
            }
        }

        session("a spell with several effect rows offers its free cast under the row that grants it", puzzle = PUZZLE) {
            val repo = bridge.cardRepository as InMemoryCardRepository
            val name = "Kari Zev's Expertise"
            val forgeShape = repo.findByGrpId(repo.findGrpIdByName(name)!!)!!
            repo.registerAbilityLocalization(CONTROL_ROW, AbilityLocalization("Gain control of target creature or Vehicle."))
            repo.registerAbilityLocalization(
                FREE_CAST_ROW,
                AbilityLocalization("You may cast a spell with mana value 2 or less from your hand without paying its mana cost."),
            )
            repo.registerData(
                forgeShape.copy(
                    abilityIds = listOf(CONTROL_ROW to 0, FREE_CAST_ROW to 0),
                    abilityCategories = List(2) { SPELL_EFFECT_ABILITY_CATEGORY },
                    abilityKinds = List(2) { SlotKind.fromCategory(SPELL_EFFECT_ABILITY_CATEGORY) },
                ),
                name,
            )
            bridge.evictAbilityRegistry(human.hand.card(name).id)
            try {
                castSpellByName(name)
                val targetRow =
                    allMessages
                        .last { it.hasSelectTargetsReq() }
                        .selectTargetsReq.targetsList
                        .single()
                        .targetingAbilityGrpId
                selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
                passUntil(maxPasses = 8) { pendingFreeCastOffer() != null }
                val offer = pendingFreeCastOffer()!!.actionsAvailableReq.actionsList.first { it.actionType == ActionType.Cast }
                submitAction(offer)
                selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
                val option =
                    allMessages
                        .persistentAnnotationsOfType(AnnotationType.CastingTimeOption)
                        .last { it.detailInt("alternateCostGrpId") == 149 }
                assertSoftly {
                    targetRow shouldBe CONTROL_ROW
                    offer.abilityGrpId shouldBe FREE_CAST_ROW
                    option.detailInt("castAbilityGrpId") shouldBe FREE_CAST_ROW
                }
            } finally {
                repo.registerData(forgeShape, name)
            }
        }

        session(
            "The Infamous Cruelclaw's cast for a discard keeps the yes/no though Memory Plunder's own spell is free",
            forgeCatalog = true,
            puzzle = CRUELCLAW_PUZZLE,
        ) {
            holdNextOptionalAction()
            passUntil(maxPasses = 20) { phase() == "COMBAT_DECLARE_ATTACKERS" } shouldBe true
            declareAttackers(listOf(human.battlefield.iid("The Infamous Cruelclaw")))
            passUntil(maxPasses = 12) { allMessages.any { it.hasOptionalActionMessage() } || pendingFreeCastOffer() != null } shouldBe
                true
            assertSoftly {
                allMessages.any { it.hasOptionalActionMessage() } shouldBe true
                pendingFreeCastOffer() shouldBe null
            }
        }

        session(
            "Dreadhorde Arcanist's free cast names its attack trigger, whose prompt the offer carries",
            puzzle = ARCANIST_PUZZLE,
        ) {
            holdNextOptionalAction()
            passUntil(maxPasses = 20) { phase() == "COMBAT_DECLARE_ATTACKERS" } shouldBe true
            declareAttackers(listOf(human.battlefield.iid("Dreadhorde Arcanist")))
            passUntil(maxPasses = 8) {
                allMessages.last().hasSelectTargetsReq() ||
                    allMessages.last().hasActionsAvailableReq() &&
                    allMessages.last().prompt.promptId != PromptIds.PASS_PRIORITY
            }
            if (allMessages.last().hasSelectTargetsReq()) {
                selectTargets(
                    listOf(bridge.instanceId(human.getZone(forge.game.zone.ZoneType.Graveyard).cards.single())),
                )
            }
            passUntil(maxPasses = 8) { pendingFreeCastOffer() != null } shouldBe true
            val offer = pendingFreeCastOffer()!!
            val cast = offer.actionsAvailableReq.actionsList.first()
            assertSoftly {
                cast.actionType shouldBe ActionType.Cast
                cast.abilityGrpId shouldBe 133064
                cast.alternativeGrpId shouldBe 149
                offer.prompt.promptId shouldBe 7445
            }
        }
    })

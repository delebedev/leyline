package leyline.bridge.forge

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.forge.PlayerController

/**
 * Pins the [leyline.bridge.forge.PlayerController] override surface.
 *
 * Forge dispatches through single inheritance — the class must keep hosting every
 * override. Any addition or removal is a spec change that must update the expected
 * set below in the same commit.
 *
 * See [leyline.bridge.forge.PlayerController]'s KDoc for the pattern this guardrail supports.
 */
class PlayerControllerStructureTest :
    FunSpec({

        tags(UnitTag)

        // The expected PCHuman override surface. Alphabetical for review stability.
        val expectedOverrides =
            setOf(
                "announceRequirements",
                "applyManaToCost",
                "arrangeForScry",
                "arrangeForSurveil",
                "assignCombatDamage",
                "chooseBinary",
                "chooseCardsForConvokeOrImprovise",
                "chooseCardsForCollectEvidence",
                "chooseCardsForCost",
                "chooseCardsForEffect",
                "chooseCardsForExileCost",
                "chooseCardsForRevealCost",
                "chooseCardsForTapCost",
                "chooseCardsForZoneChange",
                "chooseCardsPile",
                "chooseCardsToDelve",
                "chooseCardsToDiscardFrom",
                "chooseCardsToDiscardToMaximumHandSize",
                "chooseCardsToDiscardUnlessType",
                "chooseCardsToRevealFromHand",
                "chooseColor",
                "chooseColorAllowColorless",
                "chooseColors",
                "chooseEntitiesForEffect",
                "chooseModeForAbility",
                "chooseNewTargetsFor",
                "chooseNumber",
                "chooseNumberForCostReduction",
                "chooseNumberForKeywordCost",
                "chooseOptionalCosts",
                "choosePermanentsToDestroy",
                "choosePermanentsToSacrifice",
                "chooseProtectionType",
                "choosePlayerToAssistPayment",
                "chooseSingleEntityForEffect",
                "chooseSingleCardFace",
                "chooseCardName",
                "chooseSingleSpellForEffect",
                "chooseSingleStaticAbility",
                "chooseSomeType",
                "notifyOfValue",
                "chooseSpellAbilityToPlay",
                "chooseSpellAbilitiesForEffect",
                "chooseSingleReplacementEffect",
                "chooseSaToActivateFromOpeningHand",
                "chooseStartingPlayer",
                "chooseTargetsFor",
                "confirmAction",
                "confirmBidAction",
                "confirmPayment",
                "confirmReplacementEffect",
                "confirmStaticApplication",
                "confirmTrigger",
                "declareAttackers",
                "declareBlockers",
                "enlistAttackers",
                "exertAttackers",
                "getCostDecisionMaker",
                "helpPayForAssistSpell",
                "isAI",
                "isGuiPlayer",
                "mulliganKeepHand",
                "orderAndPlaySimultaneousSa",
                "orderMoveToZoneList",
                "orderSimultaneousSa",
                "payCombatCost",
                "payCostToPreventEffect",
                "payManaCost",
                "playChosenSpellAbility",
                "playSaFromPlayEffect",
                "playTrigger",
                "reveal",
                "selectTargetsInteractively",
                "specifyManaCombo",
                "tuckCardsViaMulligan",
                "vote",
                "willPutCardOnTop",
            )

        test("PlayerController declares exactly the expected overrides") {
            val clazz = PlayerController::class.java
            // Deduplicate by (name, parameterTypes) — not by name alone — so that an
            // accidental overload addition (two methods with the same name and different
            // signatures) cannot pass silently.
            val overridingMethods =
                clazz.declaredMethods
                    .asSequence()
                    .filter { !it.isSynthetic }
                    .filter {
                        !java.lang.reflect.Modifier
                            .isPrivate(it.modifiers)
                    }.filter {
                        !java.lang.reflect.Modifier
                            .isStatic(it.modifiers)
                    }.filter { it.isDeclaredInAnyAncestor(clazz.superclass) }
                    .distinctBy { m -> m.name to m.parameterTypes.toList() }
                    .toList()

            overridingMethods.map { it.name }.toSet() shouldBe expectedOverrides
            // chooseNumber has three overloads (range, range+params, list-of-values),
            // chooseCardsToDiscardFrom has two overloads (with/without visible cards),
            // reveal has two overloads (CardCollectionView and List<CardView>),
            // and chooseSingleCardFace has predicate and finite-list overloads.
            // The (name, paramTypes) count exceeds the unique-name count by 5.
            overridingMethods.size shouldBe expectedOverrides.size + 5
        }

        // Every decision Forge's PlayerController declares abstract that Leyline does not override is
        // answered by Forge's human controller. Each is listed with what covers it: a prompt the
        // player answers through ClientGuiGame, a "Decisions answered for the player" row or an
        // "Accepted" bullet in docs/protocol/implementation.md, or not a decision at all.
        val inheritedDecisions =
            mapOf(
                "chooseCardToKeepStickers" to "prompt: chooseSingleEntityForEffect",
                "chooseCardsForEffectMultiple" to "prompt: chooseCardsForEffect per group",
                "chooseCardsForSplice" to "prompt: ClientGuiGame.many",
                "chooseContraptionsToCrank" to "prompt: ClientGuiGame.many",
                "chooseCounterType" to "prompt: ClientGuiGame.one",
                "chooseDiceToReroll" to "prompt: ClientGuiGame.many",
                "chooseFlipResult" to "prompt: ClientGuiGame.one",
                "chooseKeywordForPump" to "prompt: ClientGuiGame.one",
                "choosePDRollToIgnore" to "prompt: ClientGuiGame.one",
                "chooseRollSwapValue" to "prompt: ClientGuiGame.oneOrNone",
                "chooseRollToIgnore" to "prompt: ClientGuiGame.one",
                "chooseRollToModify" to "prompt: ClientGuiGame.oneOrNone",
                "chooseRollToSwap" to "prompt: ClientGuiGame.oneOrNone",
                "chooseSector" to "prompt: ClientGuiGame.one",
                "chooseSingleCardForZoneChange" to "prompt: chooseSingleEntityForEffect",
                "chooseSingleCardState" to "prompt: ClientGuiGame.one",
                "chooseSprocket" to "prompt: ClientGuiGame.getChoices",
                "chooseSticker" to "prompt: ClientGuiGame.one or getChoices",
                "chooseStickerNamePosition" to "prompt: ClientGuiGame.one",
                "chooseTarget" to "prompt: ClientGuiGame.getChoices",
                "divideShield" to "prompt: ClientGuiGame.assignGenericAmount",
                "getAbilityToPlay" to "prompt: ClientGuiGame.getAbilityToPlay",
                "orderAttackers" to "not reached: legacy combatant ordering is off",
                "orderBlocker" to "not reached: legacy combatant ordering is off",
                "orderBlockers" to "not reached: legacy combatant ordering is off",
                "payCostDuringRoll" to "prompt: the cost's own payment decisions",
                "chooseManaFromPool" to "Accepted: the pool mana spent",
                "orderCosts" to "Accepted: cost part order",
                "chooseCardsYouWonToAddToDeck" to "Accepted: ante",
                "chooseStartingHand" to "Accepted: Backup Plan starting hands",
                "sideboard" to "Accepted: sideboarding between games",
                "autoPassCancel" to "not a decision",
                "awaitNextInput" to "not a decision",
                "cancelAwaitNextInput" to "not a decision",
                "playSpellAbilityNoStack" to "not a decision: plays an ability already chosen",
                "revealAISkipCards" to "not a decision: a reveal",
                "revealAnte" to "not a decision: a reveal",
                "revealUnsupported" to "not a decision: a reveal",
            )

        test("every Forge decision is overridden or listed with what answers it") {
            val decisions =
                forge.game.player.PlayerController::class.java.declaredMethods
                    .filter {
                        java.lang.reflect.Modifier
                            .isAbstract(it.modifiers)
                    }.map { it.name }
                    .toSet()
            val overridden = expectedOverrides intersect decisions

            assertSoftly {
                // A new Forge decision must be routed in PlayerController or listed above.
                (decisions - overridden - inheritedDecisions.keys).shouldBeEmpty()
                // A listed decision Leyline now overrides, or Forge no longer declares, comes off the list.
                (inheritedDecisions.keys intersect expectedOverrides).shouldBeEmpty()
                (inheritedDecisions.keys - decisions).shouldBeEmpty()
            }
        }
    })

private fun java.lang.reflect.Method.isDeclaredInAnyAncestor(start: Class<*>?): Boolean {
    var cls: Class<*>? = start
    while (cls != null) {
        if (cls.declaredMethods.any { it.name == name && it.parameterTypes.contentEquals(parameterTypes) }) {
            return true
        }
        cls = cls.superclass
    }
    return false
}

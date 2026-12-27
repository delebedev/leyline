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
                "chooseCardsForEffectMultiple",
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
                "payAttackCosts",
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
                "chooseAbilityToModifyWith(List, String)" to "prompt: ClientGuiGame.oneOrNone",
                "chooseCardName(SpellAbility, List, String)" to "prompt: ClientGuiGame.one of the card faces",
                "chooseCardToKeepStickers(CardCollectionView)" to "prompt: chooseSingleEntityForEffect",
                "chooseCardsForSplice(SpellAbility, List)" to "prompt: ClientGuiGame.many",
                "chooseContraptionsToCrank(List)" to "prompt: ClientGuiGame.many",
                "chooseCounterType(List, SpellAbility, String, Map)" to "prompt: ClientGuiGame.one",
                "chooseDiceToReroll(List, int, int)" to "prompt: ClientGuiGame.many",
                "chooseFlipResult(SpellAbility, Player, boolean)" to "prompt: ClientGuiGame.one",
                "chooseKeywordForPump(List, SpellAbility, String, Card)" to "prompt: ClientGuiGame.one",
                "choosePDRollToIgnore(List)" to "prompt: ClientGuiGame.one",
                "chooseRollSwapValue(List, Integer, int, int)" to "prompt: ClientGuiGame.oneOrNone",
                "chooseRollToIgnore(List)" to "prompt: ClientGuiGame.one",
                "chooseRollToModify(List)" to "prompt: ClientGuiGame.oneOrNone",
                "chooseRollToSwap(List)" to "prompt: ClientGuiGame.oneOrNone",
                "chooseSector(Card, String, List)" to "prompt: ClientGuiGame.one",
                "chooseSingleCardForZoneChange(ZoneType, List, SpellAbility, CardCollection, DelayedReveal, String, boolean, Player)" to
                    "prompt: chooseSingleEntityForEffect",
                "chooseSingleCardState(SpellAbility, List, String, Map)" to "prompt: ClientGuiGame.one",
                "chooseSprocket(Card, List)" to "prompt: ClientGuiGame.getChoices",
                "chooseSticker(List, Card, SpellAbility, boolean)" to "prompt: ClientGuiGame.one or getChoices",
                "chooseStickerNamePosition(Sticker, Card)" to "prompt: ClientGuiGame.one",
                "chooseTarget(SpellAbility, List)" to "prompt: ClientGuiGame.getChoices",
                "divideShield(Card, Map, int)" to "prompt: ClientGuiGame.assignGenericAmount",
                "getAbilityToPlay(Card, List, ITriggerEvent)" to "prompt: ClientGuiGame.getAbilityToPlay",
                "orderAttackers(Card, CardCollection)" to "not reached: legacy combatant ordering is off",
                "orderBlocker(Card, Card, CardCollection)" to "not reached: legacy combatant ordering is off",
                "orderBlockers(Card, CardCollection)" to "not reached: legacy combatant ordering is off",
                "payCostDuringRoll(Cost, SpellAbility)" to "prompt: the cost's own payment decisions",
                "chooseManaFromPool(List)" to "Accepted: the pool mana spent",
                "orderCosts(List)" to "Accepted: cost part order",
                "chooseCardsYouWonToAddToDeck(List)" to "Accepted: ante",
                "chooseStartingHand(List)" to "Accepted: Backup Plan starting hands",
                "sideboard(Deck, GameType, String)" to "Accepted: sideboarding between games",
                "autoPassCancel()" to "not a decision",
                "awaitNextInput()" to "not a decision",
                "cancelAwaitNextInput()" to "not a decision",
                "playSpellAbilityNoStack(SpellAbility, boolean)" to "not a decision: plays an ability already chosen",
                "revealAISkipCards(String, Map)" to "not a decision: a reveal",
                "revealAnte(String, Multimap)" to "not a decision: a reveal",
                "revealUnsupported(Map)" to "not a decision: a reveal",
            )

        test("every Forge decision is overridden or listed with what answers it") {
            val decisions =
                forge.game.player.PlayerController::class.java.declaredMethods
                    .filter {
                        java.lang.reflect.Modifier
                            .isAbstract(it.modifiers)
                    }.map { it.signature() }
                    .toSet()
            val overridden =
                PlayerController::class.java.declaredMethods
                    .filter {
                        !it.isSynthetic &&
                            !java.lang.reflect.Modifier
                                .isStatic(it.modifiers)
                    }.map { it.signature() }
                    .toSet()
            assertSoftly {
                // A new Forge decision, or a new overload of one, must be routed in PlayerController or listed above.
                (decisions - overridden - inheritedDecisions.keys).shouldBeEmpty()
                // A listed decision Leyline now overrides, or Forge no longer declares, comes off the list.
                (inheritedDecisions.keys intersect overridden).shouldBeEmpty()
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

/** `name(ParamType, ...)` with erased simple type names, the key overloads are told apart by. */
private fun java.lang.reflect.Method.signature(): String = "$name(${parameterTypes.joinToString(", ") { it.simpleName }})"

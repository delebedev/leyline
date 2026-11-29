package leyline.testkit

import io.kotest.matchers.Matcher
import io.kotest.matchers.MatcherResult
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/**
 * Matchers for alt-cost Cast offers (Foretell, Plot, Warp, Sneak, Escape,
 * Disturb, Flashback, etc.). The alt-cost-stamp invariant — the keyword's
 * per-card ability grpId is stamped on every ManaRequirement — appears in
 * every keyword test. These matchers carry the failure-message detail that
 * inline `assertSoftly` blocks otherwise have to spell out field by field.
 *
 * ```
 * // Subject = Action? (the offer the test selected via .firstOrNull { ... }).
 * foretellOffer should beAltCostOffer(foretellAbilityGrpId)
 *
 * // Subject = ActionsAvailableReq. Searches actionsList AND inactiveActionsList
 * // for any Action where alternativeGrpId or abilityGrpId == altGrpId.
 * actions shouldNot offerAltCost(foretellAbilityGrpId)
 * ```
 *
 * The single-offer matcher asserts the universal stamp:
 *   1. The offer is non-null.
 *   2. `manaCostCount > 0` (the offer carries a mana cost — empty mana list is
 *      always wrong for hand/exile/graveyard cast offers).
 *   3. Every ManaRequirement's `abilityGrpId == altGrpId`.
 *
 * It does NOT check rail-specific fields (`abilityGrpId == 0` for the
 * Alternative rail, `grpId == 0 && facetId == 0` for Escape's minimal-emit
 * shape). Tests that want those add them inline alongside the matcher — they
 * vary by keyword and aren't part of the universal invariant.
 *
 * **Subject is `Action?` on purpose.** The selector at the call site is
 * `castOffers.firstOrNull { it.alternativeGrpId == X }`, which can return
 * null. The matcher folds the null check into the failure message ("expected
 * an alt-cost offer carrying grpId=X, got null") so the test doesn't need a
 * separate `shouldNotBe null` ahead of it.
 */

fun beAltCostOffer(altGrpId: Int): Matcher<Action?> =
    Matcher { offer ->
        val passed =
            offer != null &&
                offer.manaCostCount > 0 &&
                offer.manaCostList.all { it.abilityGrpId == altGrpId }
        val explanation =
            when {
                offer == null ->
                    "expected an alt-cost offer carrying grpId=$altGrpId, got null"
                offer.manaCostCount == 0 ->
                    "alt-cost offer for grpId=$altGrpId has manaCostCount=0 (must carry a mana cost)"
                !offer.manaCostList.all { it.abilityGrpId == altGrpId } ->
                    "alt-cost offer manaCostList must all carry abilityGrpId=$altGrpId; " +
                        "saw ${offer.manaCostList.map { it.abilityGrpId }}"
                else -> "alt-cost offer matches grpId=$altGrpId"
            }
        MatcherResult(
            passed,
            { explanation },
            { "alt-cost offer should NOT match grpId=$altGrpId, but did" },
        )
    }

fun offerAltCost(altGrpId: Int): Matcher<ActionsAvailableReq> =
    Matcher { req ->
        val activeMatches =
            req.actionsList.count {
                it.alternativeGrpId == altGrpId || it.abilityGrpId == altGrpId
            }
        val inactiveMatches =
            req.inactiveActionsList.count {
                it.alternativeGrpId == altGrpId || it.abilityGrpId == altGrpId
            }
        val passed = activeMatches + inactiveMatches > 0
        MatcherResult(
            passed,
            {
                "ActionsAvailableReq should expose an offer with alt-cost grpId=$altGrpId " +
                    "(searched ${req.actionsCount} active + ${req.inactiveActionsCount} inactive, " +
                    "found 0 matching)"
            },
            {
                "ActionsAvailableReq should NOT expose an offer with alt-cost grpId=$altGrpId " +
                    "(found $activeMatches active, $inactiveMatches inactive)"
            },
        )
    }

/** An active action carries [altGrpId]; an inactive one does not count. */
fun offerActiveAltCost(altGrpId: Int): Matcher<ActionsAvailableReq> =
    Matcher { req ->
        val matches = req.actionsList.count { it.alternativeGrpId == altGrpId || it.abilityGrpId == altGrpId }
        MatcherResult(
            matches > 0,
            { "ActionsAvailableReq should expose an active offer with alt-cost grpId=$altGrpId" },
            { "ActionsAvailableReq should NOT expose an active offer with alt-cost grpId=$altGrpId (found $matches)" },
        )
    }

/** Exactly one inactive action carries [altGrpId] as its alternative cost row. */
fun showInactiveAltCost(altGrpId: Int): Matcher<ActionsAvailableReq> =
    Matcher { req ->
        val matches = req.inactiveActionsList.count { it.alternativeGrpId == altGrpId }
        MatcherResult(
            matches == 1,
            { "ActionsAvailableReq should show one inactive action with alt-cost grpId=$altGrpId (found $matches)" },
            { "ActionsAvailableReq should not show an inactive action with alt-cost grpId=$altGrpId" },
        )
    }

fun haveManaCost(
    generic: Int = 0,
    white: Int = 0,
    blue: Int = 0,
    black: Int = 0,
    red: Int = 0,
    green: Int = 0,
    colorless: Int = 0,
    snow: Int = 0,
): Matcher<Action> =
    Matcher { action ->
        val expectedCounts =
            buildMap {
                putIfNonZero(ManaColor.Generic, generic)
                putIfNonZero(ManaColor.White_afc9, white)
                putIfNonZero(ManaColor.Blue_afc9, blue)
                putIfNonZero(ManaColor.Black_afc9, black)
                putIfNonZero(ManaColor.Red_afc9, red)
                putIfNonZero(ManaColor.Green_afc9, green)
                putIfNonZero(ManaColor.Colorless_afc9, colorless)
                putIfNonZero(ManaColor.Snow_afc9, snow)
            }
        val actualCounts =
            action.manaCostList
                .flatMap { req -> req.colorList.map { color -> color to req.count } }
                .groupingBy { it.first }
                .fold(0) { total, (_, count) -> total + count }
                .filterValues { it != 0 }
        MatcherResult(
            actualCounts == expectedCounts,
            { "expected mana cost $expectedCounts, saw $actualCounts from ${action.manaCostList}" },
            { "mana cost should not be $expectedCounts" },
        )
    }

private fun MutableMap<ManaColor, Int>.putIfNonZero(
    color: ManaColor,
    count: Int,
) {
    if (count != 0) put(color, count)
}

package leyline.architecture

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import leyline.UnitTag

/** A desktop input that a game reaches is answered by nobody. Answer it in an override before it opens. */
class DesktopInputTest :
    FunSpec({
        tags(UnitTag)

        test("no Forge callback opens a desktop input that nothing answers") {
            val paths = DesktopInputs.paths()
            assertSoftly {
                withClue("Override the callback, or add it to the exceptions with the reason no game reaches it") {
                    (paths - EXCEPTIONS.keys).map { (key, path) -> "$key\n    " + path.joinToString("\n    ") }.shouldBeEmpty()
                }
                withClue("These exceptions match nothing any more; remove them") {
                    (EXCEPTIONS.keys - paths.keys).shouldBeEmpty()
                }
            }
        }
    }) {
    private companion object {
        const val NO_STACK_VIEW = "Only for a GUI that picks targets in a stack view; ClientGuiGame keeps Forge's default, which does not"
        const val NO_BRIDGE = "Only without an action bridge, which every match and session has"

        /** Reachable in bytecode, but not in a game, each with the reason. */
        val EXCEPTIONS =
            mapOf(
                "PlayerController.chooseTargetsFor(SpellAbility) -> InputSelectStackItems" to NO_STACK_VIEW,
                "PlayerController.chooseNewTargetsFor(SpellAbility, Predicate, boolean) -> InputSelectStackItems" to NO_STACK_VIEW,
                "PlayerController.chooseSpellAbilityToPlay() -> InputPassPriority" to NO_BRIDGE,
                "PlayerController.declareAttackers(Player, Combat) -> InputAttack" to NO_BRIDGE,
                "PlayerController.declareBlockers(Player, Combat) -> InputBlock" to NO_BRIDGE,
                "CostDecision.visit(CostExile) -> InputConfirm" to
                    "Forge confirms only a whole zone (\"All\") here, which the override answers itself",
                "CostDecision.visit(CostRemoveCounter) -> InputConfirm" to
                    "Forge confirms only \"All\" here; the override answers it for a named counter, and no script leaves the counter open",
                "PlayerControllerHuman.chooseStartingHand(List) -> InputChooseStartingHand" to
                    "Only the conspiracy Backup Plan, from a deck list with a Conspiracy section; the game ends with an error",
            )
    }
}

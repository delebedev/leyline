package leyline.architecture

import forge.LobbyPlayer
import forge.game.Game
import forge.game.card.Card
import forge.game.card.CardView
import forge.game.player.Player
import forge.game.player.PlayerActionConfirmMode
import forge.gui.interfaces.IGuiGame
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import forge.game.player.PlayerController as ForgePlayerController

/**
 * A violation is fixed by declaring the named parameter nullable in the Kotlin override.
 * [ForgeNullArguments] says how the overrides and calls are found.
 */
class ForgeNullArgumentTest :
    FunSpec({

        tags(UnitTag)

        val overrides = ForgeNullArguments.engineOverrides()
        val calls = ForgeNullArguments.nullCalls(overrides)

        test("no Kotlin override declares non-null a parameter Forge passes null") {
            ForgeNullArguments.violations(overrides, calls).shouldBeEmpty()
        }

        test("the check covers every engine class that overrides confirmStaticApplication") {
            val expected =
                setOf(
                    "leyline.bridge.forge.PlayerController.confirmStaticApplication",
                    "leyline.bridge.AutomaticPayer\$Questioned.confirmStaticApplication",
                )
            overrides.map { it.kotlinMethod }.filter { it in expected }.toSet() shouldBe expected
        }

        test("a non-null confirmation mode is reported with the Forge calls that pass null") {
            val violations = ForgeNullArguments.violations(ForgeNullArguments.overridesIn(NonNullMode::class.java), calls)

            assertSoftly {
                violations.map { it.substringBefore(" at ") }.toSet() shouldBe
                    setOf("${NonNullMode::class.java.name}.confirmStaticApplication declares 'mode' non-null, but Forge passes null")
                violations.map { it.substringAfterLast('/').substringBefore(':') } shouldContain "StaticAbilitySurveilNum.java"
            }
        }

        test("a null passed to one overload is not reported on another") {
            val fixture = ForgeNullArguments.overridesIn(NonNullSourceChoices::class.java)
            val sourceChoices =
                fixture
                    .single()
                    .nonNull.entries
                    .single { it.value == "sourceChoices" }
                    .key

            // Forge passes null at the same position of the overload that takes one count.
            calls.filter { it.method.name == "many" && sourceChoices in it.nullPositions }.shouldNotBeEmpty()
            ForgeNullArguments.violations(fixture, calls).shouldBeEmpty()
        }
    })

private abstract class NonNullMode(
    game: Game,
    player: Player,
    lobbyPlayer: LobbyPlayer,
) : ForgePlayerController(game, player, lobbyPlayer) {
    override fun confirmStaticApplication(
        hostCard: Card,
        mode: PlayerActionConfirmMode,
        message: String?,
        logic: String?,
    ): Boolean = false
}

private abstract class NonNullSourceChoices : IGuiGame {
    override fun <T : Any?> many(
        title: String,
        topCaption: String,
        min: Int,
        max: Int,
        sourceChoices: List<T>,
        c: CardView?,
    ): List<T> = sourceChoices
}

package leyline.bridge.interaction

import forge.card.GamePieceType
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.player.PlayerActionConfirmMode
import forge.game.spellability.AbilitySub
import forge.game.zone.ZoneType
import forge.util.Lang
import forge.util.Localizer
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.bridge.handoff.AutomaticAnswerRule
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.game.mapping.PromptIds
import leyline.testkit.Board
import leyline.testkit.BoardTest

class ConfirmActionPlannerTest :
    BoardTest({
        lateinit var board: Board
        // Commander view updates and Paradigm traits require real Forge card context, not a running game loop.
        beforeEach { board = startWithBoard { _, _, _ -> } }

        fun confirmCard(id: Int): Card = Card(id, board.game).also { it.name = "Synthetic source" }

        fun confirmAbility(
            api: ApiType,
            params: Map<String, String> = emptyMap(),
        ): AbilitySub = AbilitySub(api, confirmCard(1), null, params)

        fun paradigmCopy(): Card =
            confirmCard(20).also { copy ->
                copy.gamePieceType = GamePieceType.TOKEN
                copy.copiedPermanent = addCard("Germination Practicum", board.human, ZoneType.Hand)
            }

        test("optional confirmation shapes carry distinct defaults and snapshot policy ahead of parity") {
            data class Case(
                val api: ApiType,
                val params: Map<String, String>,
                val default: Boolean,
                val snapshot: Boolean,
                val promptId: Int?,
            )
            val cases =
                listOf(
                    Case(ApiType.Endure, emptyMap(), true, false, PromptIds.ENDURE_PUT_COUNTERS),
                    Case(ApiType.CopySpellAbility, mapOf("Optional" to "True"), false, true, null),
                    Case(ApiType.RearrangeTopOfLibrary, mapOf("MayShuffle" to "True"), false, true, PromptIds.OPTIONAL_SHUFFLE),
                    Case(ApiType.Repeat, mapOf("RepeatOptional" to "True"), false, true, PromptIds.OPTIONAL_REPEAT_PROCESS),
                    Case(ApiType.Repeat, mapOf("RepeatOptional" to "False"), false, true, PromptIds.OPTIONAL_REPEAT_PROCESS),
                )
            for (case in cases) {
                val sa = confirmAbility(case.api, case.params)
                val shown = confirmCard(42)
                val plan =
                    ConfirmActionPlanner
                        .plan(sa, null, null, listOf("Odd", "Even"), shown)
                        .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
                assertSoftly {
                    plan.hostCard shouldBe shown
                    plan.defaultOnTimeout shouldBe case.default
                    plan.forceSnapshotBeforePrompt shouldBe case.snapshot
                    plan.prompt?.promptId shouldBe case.promptId
                }
            }
        }

        test("commander destination precedes optional shapes but follows Paradigm acceptance") {
            val paradigm = ConfirmActionPlan.Automatic(AutomaticAnswerRule.ParadigmCopyCast)
            val commander = confirmCard(42).also { it.setCommander(true) }
            for (sa in listOf(
                confirmAbility(ApiType.Endure),
                confirmAbility(ApiType.CopySpellAbility, mapOf("Optional" to "True")),
                confirmAbility(ApiType.RearrangeTopOfLibrary, mapOf("MayShuffle" to "True")),
                confirmAbility(ApiType.Repeat, mapOf("RepeatOptional" to "True")),
            )) {
                ConfirmActionPlanner.plan(
                    sa,
                    PlayerActionConfirmMode.ChangeZoneToAltDestination,
                    null,
                    listOf(),
                    commander,
                ) shouldBe
                    ConfirmActionPlan.CommanderReturn(commander)
            }
            // Two named destinations are the effect's own question, also about a commander.
            ConfirmActionPlanner
                .plan(
                    confirmAbility(ApiType.ChangeZone),
                    PlayerActionConfirmMode.ChangeZoneToAltDestination,
                    null,
                    listOf("Top", "Bottom"),
                    commander,
                ).shouldBeInstanceOf<ConfirmActionPlan.Choice>()
            val copy = paradigmCopy().also { it.setCommander(true) }
            ConfirmActionPlanner.plan(
                confirmAbility(ApiType.Endure),
                PlayerActionConfirmMode.ChangeZoneToAltDestination,
                null,
                null,
                copy,
            ) shouldBe
                paradigm
        }

        test("optional zone transfer confirmation retains agency only in its resolving callback") {
            val move = confirmAbility(ApiType.ChangeZone, mapOf("Optional" to "True"))
            val plan =
                ConfirmActionPlanner
                    .plan(move, PlayerActionConfirmMode.ChangeZoneGeneral, null, null, null)
                    .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
            assertSoftly {
                plan.hostCard shouldBe move.hostCard
                plan.defaultOnTimeout shouldBe false
                plan.forceSnapshotBeforePrompt shouldBe true
                ConfirmActionPlanner.plan(move, null, null, null, null).shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
                ConfirmActionPlanner
                    .plan(confirmAbility(ApiType.ChangeZone), PlayerActionConfirmMode.ChangeZoneGeneral, null, null, null)
                    .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
                    .logContext shouldBe "confirmAction"
            }
        }

        test("shown card owns commander classification instead of an unrelated ability host") {
            val commander = confirmCard(1).also { it.setCommander(true) }
            val sa = AbilitySub(ApiType.Draw, commander, null, emptyMap())
            assertSoftly {
                ConfirmActionPlanner.plan(sa, PlayerActionConfirmMode.ChangeZoneToAltDestination, null, null, null) shouldBe
                    ConfirmActionPlan.CommanderReturn(commander)
                ConfirmActionPlanner
                    .plan(sa, PlayerActionConfirmMode.ChangeZoneToAltDestination, null, null, confirmCard(2))
                    .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
                    .logContext shouldBe "confirmAction"
                ConfirmActionPlanner
                    .plan(sa, null, null, null, commander)
                    .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
                    .hostCard shouldBe commander
            }
        }

        test("only the complete Paradigm free cast or an explicitly shown copy auto-accepts") {
            val paradigm = ConfirmActionPlan.Automatic(AutomaticAnswerRule.ParadigmCopyCast)
            val copy = paradigmCopy()
            val sa = AbilitySub(ApiType.CopySpellAbility, copy, null, mapOf("Optional" to "True", "WithoutManaCost" to "True"))
            sa.isCastFromPlayEffect = true
            ConfirmActionPlanner.plan(sa, null, null, null, null) shouldBe paradigm
            sa.isCastFromPlayEffect = false
            ConfirmActionPlanner.plan(sa, null, null, null, null).shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
            val ordinary = confirmAbility(ApiType.Draw, mapOf("WithoutManaCost" to "True"))
            ordinary.isCastFromPlayEffect = true
            ConfirmActionPlanner.plan(ordinary, null, null, null, null).shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
            ConfirmActionPlanner.plan(ordinary, null, null, null, copy) shouldBe paradigm
            val noFreeCast = AbilitySub(ApiType.Draw, copy, null, emptyMap())
            noFreeCast.isCastFromPlayEffect = true
            ConfirmActionPlanner.plan(noFreeCast, null, null, null, null).shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
        }

        test("optional parameters on adjacent APIs and nonoptional siblings ask through the optional gate") {
            val cases =
                listOf(
                    confirmAbility(ApiType.Draw, mapOf("Optional" to "True", "MayShuffle" to "True")),
                    confirmAbility(ApiType.CopySpellAbility),
                    confirmAbility(ApiType.RearrangeTopOfLibrary),
                    confirmAbility(ApiType.Repeat),
                    confirmAbility(ApiType.Draw, mapOf("RepeatOptional" to "True")),
                )
            for (sa in cases) {
                val plan =
                    ConfirmActionPlanner
                        .plan(sa, null, null, null, null)
                        .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
                assertSoftly {
                    plan.hostCard shouldBe sa.hostCard
                    plan.defaultOnTimeout shouldBe false
                    plan.forceSnapshotBeforePrompt shouldBe true
                    plan.logContext shouldBe "confirmAction"
                    plan.prompt?.promptId shouldBe null
                }
            }
        }

        test("classification uses the callback subability rather than promoting an enclosing effect") {
            for ((callback, promptId) in listOf(
                confirmAbility(ApiType.RearrangeTopOfLibrary, mapOf("MayShuffle" to "True")) to PromptIds.OPTIONAL_SHUFFLE,
                confirmAbility(ApiType.Repeat, mapOf("RepeatOptional" to "True")) to PromptIds.OPTIONAL_REPEAT_PROCESS,
            )) {
                val wrapper = confirmAbility(ApiType.Draw).also { it.subAbility = callback }
                ConfirmActionPlanner
                    .plan(wrapper, null, null, null, null)
                    .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
                    .logContext shouldBe "confirmAction"
                ConfirmActionPlanner
                    .plan(callback, null, null, null, null)
                    .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
                    .prompt
                    ?.promptId shouldBe promptId
            }
        }

        test("an effect's own you-may question asks with the effect's prompt") {
            val beastie = addCard("Patchwork Beastie", board.human)
            val mill = generateSequence(beastie.triggers.first().ensureAbility()) { it.subAbility }.first { it.api == ApiType.Mill }
            val question = Localizer.getInstance().getMessage("lblDoYouWantToMill", Lang.nounWithNumeral(1, "card"), "")
            assertSoftly {
                ConfirmActionPlanner
                    .plan(mill, null, question, null, beastie)
                    .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
                    .prompt
                    ?.promptId shouldBe PromptIds.OPTIONAL_MILL_1
                // Another question about the same effect has no prompt of its own.
                ConfirmActionPlanner
                    .plan(mill, null, "Something else?", null, beastie)
                    .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
                    .prompt shouldBe null
            }
        }

        test("parity preserves offered order and rejects incomplete duplicate and oversized domains") {
            for ((labels, ids) in listOf(listOf("Odds", "Evens") to listOf(1, 0), listOf("even", "odd") to listOf(0, 1))) {
                val plan =
                    ConfirmActionPlanner
                        .plan(null, null, null, labels, null)
                        .shouldBeInstanceOf<ConfirmActionPlan.Choice.Parity>()
                assertSoftly {
                    plan.options shouldBe labels
                    plan.optionIds shouldBe ids
                    plan.route.semantic shouldBe PromptSemantic.StaticParityChoice
                    plan.sourceEntityId shouldBe null
                }
            }
            for (labels in listOf(listOf("Odd"), listOf("Odd", "Odds"), listOf("Odd", "Other"), listOf("Odd", "Even", "Other"))) {
                ConfirmActionPlanner.plan(null, null, null, labels, null).shouldBeInstanceOf<ConfirmActionPlan.Choice.Labels>()
            }
        }

        test("Forge labels ask as a named choice that snapshots labels and normalizes only the static source id") {
            val labels = mutableListOf("Keep", "Change")
            val plan =
                ConfirmActionPlanner
                    .plan(confirmAbility(ApiType.Draw), null, null, labels, confirmCard(0))
                    .shouldBeInstanceOf<ConfirmActionPlan.Choice.Labels>()
            labels.clear()
            assertSoftly {
                plan.options shouldBe listOf("Keep", "Change")
                plan.sourceEntityId shouldBe null
                plan.route.semantic shouldBe PromptSemantic.NamedChoice
                plan.route.shouldBeInstanceOf<ResolvedPromptRoute.StaticChoice>()
            }
        }

        test("a Yes or No confirmation without a card to show asks as a named choice") {
            ConfirmActionPlanner
                .plan(null, null, "Continue?", emptyList(), null)
                .shouldBeInstanceOf<ConfirmActionPlan.Choice.Labels>()
                .options shouldBe listOf("Yes", "No")
        }

        test("Explore uses the resolving effect as source and the shown card as recipient without inspecting text") {
            val revealed = confirmCard(42)
            val explore = confirmAbility(ApiType.Explore)
            val plan =
                ConfirmActionPlanner
                    .plan(explore, null, null, null, revealed)
                    .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
            assertSoftly {
                plan.hostCard shouldBe revealed
                plan.prompt?.effectSource shouldBe explore
                plan.prompt?.card shouldBe revealed
                plan.prompt?.promptId shouldBe PromptIds.OPTIONAL_EXPLORE_GRAVEYARD
                plan.defaultOnTimeout shouldBe false
                plan.forceSnapshotBeforePrompt shouldBe true
            }
        }

        test("optional sacrifice confirmations without a shown card ask about the ability host") {
            val sacrifice = confirmAbility(ApiType.Sacrifice, mapOf("Optional" to "True"))
            ConfirmActionPlanner
                .plan(sacrifice, null, "Do you want to sacrifice?", null, null)
                .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
                .hostCard shouldBe sacrifice.hostCard
        }

        test("named automatic rules cover the play-card, Discover and cancel-search confirmations only") {
            val localizer = Localizer.getInstance()
            val shown = confirmCard(42)
            val play = confirmAbility(ApiType.Play, mapOf("Optional" to "True"))
            val playMessage = localizer.getMessage("lblDoYouWantPlayCard", "Opt")
            val cancelSearch = localizer.getMessage("lblCancelSearchUpToSelectNumCards", "2")
            val search = confirmAbility(ApiType.ChangeZone, mapOf("Optional" to "True", "Origin" to "Library"))
            assertSoftly {
                ConfirmActionPlanner.plan(play, null, playMessage, null, shown) shouldBe
                    ConfirmActionPlan.Automatic(AutomaticAnswerRule.PlayEffectPrecedesOptionalCast)
                ConfirmActionPlanner.plan(
                    play,
                    null,
                    localizer.getMessage("lblDoYouWantPlayCardTransformed", "Opt"),
                    null,
                    shown,
                ) shouldBe ConfirmActionPlan.Automatic(AutomaticAnswerRule.PlayEffectPrecedesOptionalCast)
                ConfirmActionPlanner.plan(
                    confirmAbility(ApiType.Discover),
                    null,
                    localizer.getMessage("lblDiscoverChoice", "Opt"),
                    listOf("Cast", "Hand"),
                    shown,
                ) shouldBe ConfirmActionPlan.Automatic(AutomaticAnswerRule.PlayEffectPrecedesOptionalCast)
                ConfirmActionPlanner.plan(search, PlayerActionConfirmMode.ChangeZoneGeneral, cancelSearch, null, null) shouldBe
                    ConfirmActionPlan.Automatic(AutomaticAnswerRule.SearchSelectionSubmitted)
                // The same callbacks with other messages, or without a card to play, still ask.
                ConfirmActionPlanner
                    .plan(play, null, playMessage, null, null)
                    .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
                ConfirmActionPlanner
                    .plan(play, null, "Do you want to play?", null, shown)
                    .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
                ConfirmActionPlanner
                    .plan(search, PlayerActionConfirmMode.ChangeZoneGeneral, "Search your library?", null, null)
                    .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
                    .logContext shouldBe "confirmAction:OptionalZoneChange"
                ConfirmActionPlanner
                    .plan(search, null, cancelSearch, null, null)
                    .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
            }
        }

        test("a search with alternative zones searches exactly the zones chosen in its one zone choice") {
            val alternatives = listOf(ZoneType.Graveyard, ZoneType.Hand)
            val firstQuestion = Localizer.getInstance().getMessage("lblSearchLibrary") + " 1 cards match"
            for (optional in listOf(true, false)) {
                val params =
                    mapOf("Origin" to "Library", "OriginAlternative" to "Graveyard,Hand") +
                        if (optional) mapOf("Optional" to "True") else emptyMap()
                val sa = confirmAbility(ApiType.ChangeZone, params)
                val plan =
                    ConfirmActionPlanner
                        .plan(sa, PlayerActionConfirmMode.ChangeZoneFromAltSource, firstQuestion, null, null)
                        .shouldBeInstanceOf<ConfirmActionPlan.SearchZones>()
                plan shouldBe ConfirmActionPlan.SearchZones(alternatives, optional, sourceEntityId = 1)
                val choices =
                    plan.zones.indices.flatMap { size -> plan.zones.combinations(size + 1) } +
                        if (optional) listOf(emptyList()) else emptyList()
                for (chosen in choices) {
                    // Forge's question order for an `OriginAlternative$` search, answered by the run.
                    val run = SearchZoneRun()
                    val origin = if (run.start(sa, plan, chosen.toSet())) mutableListOf(ZoneType.Library) else mutableListOf()
                    val remaining = alternatives.toMutableList()
                    while (remaining.isNotEmpty() && origin.size + remaining.size != 1) {
                        val zone = remaining.removeAt(0)
                        if (run.answer(sa, PlayerActionConfirmMode.ChangeZoneFromAltSource, "Search your ${zone.name.lowercase()}?") ==
                            true
                        ) {
                            origin += zone
                        }
                    }
                    val searched = origin.ifEmpty { remaining }
                    val searches = !optional || run.answer(sa, PlayerActionConfirmMode.ChangeZoneGeneral, "Search your zones?") == true
                    withClue("optional=$optional chosen=$chosen") {
                        (if (searches) searched.toSet() else emptySet()) shouldBe chosen.toSet()
                    }
                }
                ConfirmActionPlanner
                    .plan(sa, PlayerActionConfirmMode.ChangeZoneFromAltSource, "Search your graveyard?", null, null)
                    .shouldBeInstanceOf<ConfirmActionPlan.OptionalAction>()
                // A required search keeps unasked alternative questions; the next resolution of
                // the same ability must still open a new zone choice at its library question.
                val run = SearchZoneRun()
                run.start(sa, plan, setOf(ZoneType.Library))
                run.answer(sa, PlayerActionConfirmMode.ChangeZoneFromAltSource, firstQuestion) shouldBe null
            }
        }
    })

private fun <T> List<T>.combinations(size: Int): List<List<T>> =
    if (size == 0) {
        listOf(emptyList())
    } else {
        indices.flatMap { i -> drop(i + 1).combinations(size - 1).map { listOf(this[i]) + it } }
    }

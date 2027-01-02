package leyline.tooling.offerdiff

import forge.game.card.Card
import forge.game.zone.ZoneType
import leyline.bridge.NonInteractiveScope
import leyline.bridge.OfferDiff
import leyline.game.data.CardRepository
import leyline.tooling.headless.HeadlessResponseMode
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.Phase

/** A bounded panel of interacting cards, exact offers and observable outcomes. */
internal class RichOfferChecks(
    private val repository: CardRepository,
) {
    private val gaps = sortedSetOf<String>()
    private var states = 0
    private var attempted = 0

    fun run(): Set<String> {
        val started = System.nanoTime()
        mapOf(
            "default stops" to ::stops,
            "opposing restrictions" to ::restrictions,
            "granted prices" to ::prices,
            "play permissions" to ::permissions,
            "mana sources and occurrences" to ::mana,
            "iterative payment" to ::payment,
        ).forEach { (axis, compare) ->
            val before = states
            val beforeAttempts = attempted
            compare()
            if (attempted == beforeAttempts) gaps += "$axis | No witness"
            println("Offer witness axis: $axis, ${states - before}/${attempted - beforeAttempts} completed")
        }
        println("Offer witnesses: $states/$attempted completed, ${gaps.size} gaps")
        println("Offer witness elapsed: ${(System.nanoTime() - started) / 1_000_000} ms")
        return gaps
    }

    private fun stops() {
        for (lands in 3..4) {
            witness(
                "Main 2 with $lands Wastes",
                hand = "Mystic Forge;Ornithopter",
                field = List(lands) { "Wastes" }.joinToString(";"),
                full = false,
            ) {
                val firstTurn = turn()
                check(castSpellByName("Ornithopter"))
                check(passUntil(maxPasses = 12) { phase() == "MAIN2" || turn() > firstTurn })
                val stopped = turn() == firstTurn && phase() == "MAIN2"
                // An automatic pass still publishes the phase transition, without a decision.
                val secondMain =
                    allMessages
                        .filter { it.hasGameStateMessage() }
                        .map { it.gameStateMessage }
                        .filter { it.turnInfo.turnNumber == firstTurn && it.turnInfo.phase == Phase.Main2_a549 }
                        .map { it.gameStateId }
                        .toSet()
                check(secondMain.isNotEmpty()) { "the game never reported the first Main 2" }
                check(allMessages.any { it.hasActionsAvailableReq() && it.gameStateId in secondMain } == stopped)
                expect("Main 2 with $lands Wastes", "default stop", lands == 4, stopped)
                if (stopped) {
                    check(resolveSpell("Mystic Forge"))
                    check(human.getCardsIn(ZoneType.Battlefield).any { it.name == "Mystic Forge" })
                }
            }
        }
    }

    private fun restrictions() {
        // CR 709.3a–b: only the named half is forbidden when choosing a half to cast.
        for (name in listOf(null, "Bottomless Pool", "Locker Room")) {
            val label = "Room named ${name ?: "neither"}"
            witness(label, "Bottomless Pool", ISLANDS, name?.let { "Meddling Mage|NamedCard:$it" } ?: "Grizzly Bears") {
                val room = human.getCardsIn(ZoneType.Hand).single()
                val offered = actions(room).map { it.actionType }
                expect(label, "left door", name != "Bottomless Pool", ActionType.CastLeftRoom in offered)
                expect(label, "right door", name != "Locker Room", ActionType.CastRightRoom in offered)
            }
        }
        witness("opposing Arbiter", "Ornithopter", ISLANDS, "Leonin Arbiter") {
            val arbiter = ai.getCardsIn(ZoneType.Battlefield).single()
            val legal = reference(arbiter).single()
            check(legal.payCosts.totalMana.genericCost == 2)
            expect("opposing Arbiter", "stackless action", true, actions(arbiter).any { it.actionType == ActionType.Special_add3 })
        }
    }

    private fun prices() {
        for (name in listOf("Extus, Oriq Overlord", "Valki, God of Lies")) {
            witness("Jodah and $name", name, "Jodah, Archmage Eternal;Plains;Island;Swamp;Mountain;Forest") {
                val card = human.getCardsIn(ZoneType.Hand).single()
                val offers = actions(card)
                val back = offers.singleOrNull { it.actionType == ActionType.CastMdfc }
                check(offers.any { it.actionType == ActionType.Cast })
                expect("Jodah and $name", "back spell", true, back != null)
                if (back != null) {
                    check(back.manaCostList.associate { it.colorList.single() to it.count } == COLOURS.associateWith { 1 })
                    if (name == "Valki, God of Lies") {
                        submitAction(back)
                        passUntilResolved(maxPasses = 8)
                        val field = human.getCardsIn(ZoneType.Battlefield)
                        check(field.any { it.name == "Tibalt, Cosmic Impostor" } && field.count { it.isLand && it.isTapped } == 5)
                    }
                }
            }
        }
    }

    private fun permissions() {
        witness(
            "permitted opposing hand",
            "Llanowar Elves",
            "Sen Triplets;Telepathy;Forest;Forest;Forest;Forest",
            extra = "aihand=Agadeem's Awakening",
        ) {
            val front = ai.getCardsIn(ZoneType.Hand).single()
            check(reference(front).isEmpty() && actions(front).isEmpty())
            check(passUntil(maxPasses = 40) { turn() == 3 && pendingPrompt()?.hasSelectTargetsReq() == true })
            selectTargets(listOf(2))
            check(passUntil(maxPasses = 10) { phase() == "MAIN1" })
            check(reference(front).count { it.isLandAbility } == 1)
            submitAction(actions(front).single { it.actionType == ActionType.PlayMdfc })
            if (allMessages.lastOrNull()?.hasOptionalActionMessage() == true || hasOptionalPayment()) respondToOptionalAction(false)
            drainSink()
            check(human.getCardsIn(ZoneType.Battlefield).any { it.name == "Agadeem, the Undercrypt" && it.owner == ai })
        }
    }

    private fun mana() {
        witness("Paid filter with a held color", "Mossfire Valley;Grizzly Bears;Hill Giant", "Forest", full = false) {
            val firstTurn = turn()
            val bears = human.getCardsIn(ZoneType.Hand).single { it.name == "Grizzly Bears" }
            check(playLand("Mossfire Valley"))
            val offered = turn() == firstTurn && actions(bears).any { it.actionType == ActionType.Cast }
            expect("Paid filter with a held color", "cast", true, offered)
        }
        for ((source, instant) in listOf("Tablet of Discovery" to true, "Ancient Ziggurat;Ancient Ziggurat" to false)) {
            witness("Adventure with $source", "Bonecrusher Giant;Lightning Strike", source) {
                val giant = human.getCardsIn(ZoneType.Hand).single { it.name == "Bonecrusher Giant" }
                val strike = human.getCardsIn(ZoneType.Hand).single { it.name == "Lightning Strike" }
                check(actions(strike).any { it.actionType == ActionType.Cast } == instant)
                expect("Adventure with $source", "Stomp cast", instant, actions(giant).any { it.actionType == ActionType.CastAdventure })
            }
        }
        for (copies in 1..2) {
            witness(
                "Cryptolith Rite ×$copies",
                "Ornithopter",
                List(copies) { "Cryptolith Rite" }.joinToString(";") + ";Grizzly Bears",
            ) {
                val bears = human.getCardsIn(ZoneType.Battlefield).single { it.name == "Grizzly Bears" }
                val offers = actions(bears).filter { it.actionType == ActionType.ActivateMana }
                check(reference(bears).count { it.isManaAbility() } == copies)
                check(offers.size == copies && offers.map { it.uniqueAbilityId }.distinct().size == copies)
            }
        }
    }

    private fun payment() {
        witness(
            "irreversible mana during convoke",
            "Siege Wurm",
            "Forest;Forest;Forest;Forest;Forest;T:c_a_treasure_sac;Savannah Lions",
        ) {
            val lions = human.getCardsIn(ZoneType.Battlefield).single { it.name == "Savannah Lions" }
            check(castSpellByName("Siege Wurm"))
            val request = pendingPrompt()!!.payCostsReq
            val helper =
                request.paymentActions.actionsList.single {
                    it.instanceId == bridge.instanceId(lions) &&
                        it.actionType == ActionType.MakePayment
                }
            respondToMakePayment(helper.instanceId)
            val rest = pendingPrompt()!!.payCostsReq
            check(rest.manaCostList.sumOf { it.count } == request.manaCostList.sumOf { it.count } - 1)
            val treasure = human.getCardsIn(ZoneType.Battlefield).single { it.isToken }
            respondToActivateMana(
                rest.paymentActions.actionsList.single { it.instanceId == bridge.instanceId(treasure) },
                ManaColor.Green_afc9,
            )
            cancelAction()
            check(!lions.isTapped && treasure !in human.getCardsIn(ZoneType.Battlefield))
            check(human.getCardsIn(ZoneType.Hand).any { it.name == "Siege Wurm" })
        }
    }

    private fun expect(
        label: String,
        what: String,
        expected: Boolean,
        actual: Boolean,
    ) {
        if (expected != actual) gaps += "$label | $what | ${if (actual) "unexpected" else "missing"}"
    }

    private fun MatchFlowHarness.actions(card: Card): List<Action> =
        allMessages
            .last { it.hasActionsAvailableReq() }
            .actionsAvailableReq.actionsList
            .filter { it.instanceId == bridge.instanceId(card) }

    private fun MatchFlowHarness.reference(card: Card) =
        NonInteractiveScope.bestEffort { OfferDiff.forgeEnumeration(game(), human) }.filter { it.hostCard.id == card.id }

    private fun witness(
        label: String,
        hand: String,
        field: String,
        opponent: String = "Grizzly Bears",
        extra: String = "",
        full: Boolean = true,
        block: MatchFlowHarness.() -> Unit,
    ) {
        attempted++
        val settings = MatchFlowHarness.headlessEngineSettings()
        val harness =
            MatchFlowHarness(
                seed = 7L,
                cardRepositoryOverride = repository,
                fullControl = full,
                responseMode = HeadlessResponseMode.PolicyVisible,
                engineSettings = settings.copy(dev = settings.dev.copy(offerDiff = true)),
            )
        try {
            harness.connect(
                puzzleText =
                    """
                    [metadata]
                    Name:Offer witness
                    Goal:Survive
                    Turns:7
                    [state]
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=40
                    AILife=40
                    removesummoningsickness=true
                    humanhand=$hand
                    humanbattlefield=$field
                    humanlibrary=$ISLANDS
                    aibattlefield=$opponent
                    ailibrary=$ISLANDS
                    $extra
                    """.trimIndent(),
            )
            harness.block()
            checkNotNull(harness.validatingSink).assertClean()
            val snapshot = harness.bridge.offerDiffDiagnostics.snapshot()
            check(snapshot.windows > 0 && snapshot.failures.isEmpty()) { "offer comparison did not finish: $snapshot" }
            snapshot.unnamed.mapTo(gaps) { "$label | ${KnownGaps.offer(it.key)}" }
            states++
        } catch (fatal: VirtualMachineError) {
            throw fatal
        } catch (ex: Throwable) {
            gaps += "$label | Error | ${ex::class.simpleName}"
            println("Offer witness '$label' did not complete: ${ex.message}")
        } finally {
            runCatching { harness.shutdown() }
        }
    }

    private companion object {
        const val ISLANDS = "Island;Island;Island;Island;Island"
        val COLOURS = listOf(ManaColor.White_afc9, ManaColor.Blue_afc9, ManaColor.Black_afc9, ManaColor.Red_afc9, ManaColor.Green_afc9)
    }
}

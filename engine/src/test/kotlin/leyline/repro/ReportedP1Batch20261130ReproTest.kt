package leyline.repro

import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.delay
import leyline.bridge.types.SeatId
import leyline.bridge.types.StaticChoiceIds
import leyline.testkit.SessionTest
import leyline.tooling.headless.HeadlessResponseMode
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import kotlin.time.Duration.Companion.minutes

private fun note(
    tag: String,
    text: String,
) = println("REPRO[$tag] $text")

private fun MatchFlowHarness.offers(): List<Action> {
    val gs = latestPromptGsId()
    return (
        allMessages.lastOrNull { it.hasActionsAvailableReq() && it.gameStateId == gs }
            ?: allMessages.lastOrNull { it.hasActionsAvailableReq() }
    )?.actionsAvailableReq
        ?.actionsList
        .orEmpty()
}

private fun MatchFlowHarness.safeName(iid: Int) = cardByIid(iid)?.name ?: "iid$iid"

private fun MatchFlowHarness.describeOffers(): String =
    offers()
        .filter { it.actionType != ActionType.Pass && it.actionType != ActionType.FloatMana }
        .joinToString("; ") { "${it.actionType}:${safeName(it.instanceId)}(abil=${it.abilityGrpId})" }

private fun describe(m: GREToClientMessage): String =
    (
        "${m.type.name} " +
            when {
                m.hasSelectTargetsReq() -> m.selectTargetsReq.toString()
                m.hasSelectNReq() -> m.selectNReq.toString()
                m.hasSearchReq() -> m.searchReq.toString()
                m.hasOptionalActionMessage() -> m.optionalActionMessage.toString()
                m.hasPayCostsReq() -> m.payCostsReq.toString()
                m.hasCastingTimeOptionsReq() -> m.castingTimeOptionsReq.toString()
                m.hasGroupReq() -> m.groupReq.toString()
                m.hasStringInputReq() -> m.stringInputReq.toString()
                m.hasOrderReq() -> m.orderReq.toString()
                m.hasActionsAvailableReq() -> "actions(${m.actionsAvailableReq.actionsCount})"
                else -> ""
            }
    ).replace("\n", " ").take(600)

private fun MatchFlowHarness.dumpSince(
    tag: String,
    snap: Int,
) = messagesSince(snap).filter { !it.hasGameStateMessage() }.forEach { note(tag, "  msg ${describe(it)}") }

private fun MatchFlowHarness.names(
    p: forge.game.player.Player,
    z: ZoneType,
) = p.getZone(z).cards.map { it.name }

/**
 * Answers the pending prompt: optionals per [accept], [prefer] in card choices, [subtype] in
 * creature-type choices, [cardName] for name prompts; passes otherwise.
 */
private fun MatchFlowHarness.answerOnce(
    tag: String,
    prefer: String? = null,
    accept: Boolean = true,
    subtype: String = "Dragon",
    cardName: String = "Grizzly Bears",
): Boolean {
    val last = pendingPrompt() ?: allMessages.lastOrNull { !it.hasGameStateMessage() } ?: return false

    fun pick(ids: List<Int>) = ids.filter { prefer != null && safeName(it) == prefer }.ifEmpty { ids }.take(1)
    when {
        last.hasOptionalActionMessage() -> respondToOptionalAction(accept)
        last.hasStringInputReq() && pendingPrompt()?.hasStringInputReq() == true -> respondToCardName(cardName)
        last.hasSelectNReq() && last.selectNReq.staticList.number != 0 -> {
            note(tag, "static selectN list=${last.selectNReq.staticList} -> $subtype")
            respondToSelectN(listOf(requireNotNull(StaticChoiceIds.subtypeIdFor(subtype))))
        }
        last.hasOrderReq() -> {
            note(tag, "order ids=${last.orderReq.idsList.map { safeName(it) }}")
            respondToOrder(last.orderReq.idsList.map { it.toInt() })
        }
        last.hasSelectNReq() -> {
            val ids = last.selectNReq.idsList.map { it.toInt() }
            note(tag, "selectN ids=${ids.map { safeName(it) }} min=${last.selectNReq.minSel} max=${last.selectNReq.maxSel}")
            respondToSelectN(pick(ids))
        }
        last.hasSearchReq() -> {
            val ids = last.searchReq.itemsToSearchList.map { it.toInt() }
            val sought = last.searchReq.itemsSoughtList.map { it.toInt() }
            note(tag, "search items=${ids.map { safeName(it) }} sought=${sought.map { safeName(it) }}")
            respondToSearch(pick(sought))
        }
        last.hasPayCostsReq() && last.payCostsReq.hasEffectCostReq() -> {
            val ids =
                last.payCostsReq.effectCostReq.costSelection.idsList
                    .map { it.toInt() }
            note(tag, "effect cost ids=${ids.map { safeName(it) }}")
            respondToEffectCost(pick(ids))
        }
        last.hasSelectTargetsReq() -> {
            val ids =
                last.selectTargetsReq.targetsList
                    .firstOrNull()
                    ?.targetsList
                    ?.map { it.targetInstanceId }
                    .orEmpty()
            note(tag, "targets ${ids.map { safeName(it) }}")
            val chosen = if (prefer == ai.name && 2 in ids) listOf(2) else pick(ids)
            if (ids.isNotEmpty()) selectTargets(chosen) else passPriority()
        }
        else -> {
            if (game().stack.size() == 0) return false
            if (!last.hasActionsAvailableReq()) note(tag, "pass over ${describe(last)}")
            passPriority()
        }
    }
    return true
}

private fun MatchFlowHarness.drain(
    tag: String,
    prefer: String? = null,
    steps: Int = 14,
    accept: Boolean = true,
    subtype: String = "Dragon",
) {
    var step = 0
    while (step++ < steps) if (isGameOver() || !answerOnce(tag, prefer, accept, subtype)) break
}

private fun MatchFlowHarness.state(tag: String) =
    note(
        tag,
        "turn=${turn()} phase=${phase()} over=${isGameOver()} life=${human.life}/${ai.life} " +
            "hand=${names(human, ZoneType.Hand)} bf=${human.getZone(ZoneType.Battlefield).cards.groupingBy {
                "${it.name}${if (it.isCreature) " ${it.netPower}/${it.netToughness}" else ""}${if (it.isTapped) " T" else ""}${if (it.isToken) " tok" else ""}"
            }.eachCount()} gy=${names(human, ZoneType.Graveyard)} lib=${human.getZone(ZoneType.Library).size()} " +
            "aiBf=${ai.getZone(ZoneType.Battlefield).cards.groupingBy { it.name }.eachCount()} stack=${game().stack.size()}",
    )

private fun MatchFlowHarness.bf(name: String) = human.getZone(ZoneType.Battlefield).cards.filter { it.name == name }

/** Submits the Cast offer for [name] exactly as offered, with its auto-tap solution, as the Web client does. */
private fun MatchFlowHarness.castOffered(
    tag: String,
    name: String,
): Action? {
    val iid =
        human
            .getZone(ZoneType.Hand)
            .cards
            .first { it.name == name }
            .let { bridge.instanceId(it) }
    val action = offers().firstOrNull { it.actionType == ActionType.Cast && it.instanceId == iid }
    note(
        tag,
        "offer $name cost=${action?.manaCostList?.map { "${it.colorList}x${it.count}" }} " +
            "autoTap=${action?.autoTapSolution?.autoTapActionsList?.map { "${safeName(it.instanceId)}/${it.abilityGrpId}" }}",
    )
    if (action != null) submitAction(action)
    return action
}

private fun lands(
    name: String,
    n: Int,
) = List(n) { name }.joinToString(";")

private fun scuteBoard(n: Int) = List(n) { "Scute Swarm" }.joinToString(";")

class ReportedP1Batch20261130ReproTest :
    SessionTest({
        // leyline-8tq0p / leyline-w8b19: cost reducers with a filter mana source (Signet) in the auto-tap solution.
        data class Reduction(
            val tag: String,
            val battlefield: String,
            val spell: String,
        )
        for (case in listOf(
            Reduction("8tq0p sculptor + signet (replay shape)", "Etherium Sculptor;Island;Island;Azorius Signet", "Thran Dynamo"),
            Reduction(
                "8tq0p sculptor + replay mana sources",
                "Etherium Sculptor;Raffine's Tower;Talisman of Hierarchy;Azorius Signet;Mox Amber",
                "Thran Dynamo",
            ),
            Reduction(
                "8tq0p sculptor + tower + talisman + signet without mox",
                "Etherium Sculptor;Raffine's Tower;Talisman of Hierarchy;Azorius Signet",
                "Thran Dynamo",
            ),
            Reduction(
                "8tq0p sculptor + raffine's tower + signet",
                "Etherium Sculptor;Raffine's Tower;Island;Azorius Signet",
                "Thran Dynamo",
            ),
            Reduction(
                "8tq0p sculptor + talisman + signet",
                "Etherium Sculptor;Island;Talisman of Hierarchy;Azorius Signet",
                "Thran Dynamo",
            ),
            Reduction("8tq0p no reducer + talisman + signet", "Island;Talisman of Hierarchy;Azorius Signet", "Chromatic Lantern"),
            Reduction("8tq0p sculptor + three islands", "Etherium Sculptor;Island;Island;Island", "Thran Dynamo"),
            Reduction("8tq0p no reducer + signet", "Island;Island;Azorius Signet", "Chromatic Lantern"),
            Reduction("w8b19 ruby medallion + three mountains", "Ruby Medallion;Mountain;Mountain;Mountain", "Hill Giant"),
            Reduction("w8b19 ruby medallion + signet", "Ruby Medallion;Mountain;Mountain;Rakdos Signet", "Hill Giant"),
        )) {
            session(
                "${case.tag} casts ${case.spell}",
                responseMode = HeadlessResponseMode.PolicyVisible,
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=${case.spell}
                    humanbattlefield=${case.battlefield}
                    humanlibrary=Island;Island;Island
                    ailibrary=Forest;Forest;Forest
                    """.trimIndent(),
            ) {
                val tag = case.tag.substringBefore(' ')
                note(tag, "${case.tag}: offers=${describeOffers()}")
                val snap = messageSnapshot()
                val offered = castOffered(tag, case.spell)
                drain(tag)
                dumpSince(tag, snap)
                state(tag)
                withClue("${case.spell} is offered") { offered shouldNotBe null }
                withClue("${case.spell} resolves onto the battlefield") { bf(case.spell).size shouldBe 1 }
            }
        }

        // leyline-8lf5f: crew on an Imposter Mech that entered as a copy of an opponent's creature.
        for (copy in listOf(true, false)) {
            session(
                "8lf5f imposter mech ${if (copy) "copying grizzly bears" else "as itself"} crews 3",
                responseMode = HeadlessResponseMode.PolicyVisible,
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=Imposter Mech
                    humanbattlefield=Island;Island;Craw Wurm
                    humanlibrary=Island;Island;Island
                    aibattlefield=Grizzly Bears
                    ailibrary=Forest;Forest;Forest
                    """.trimIndent(),
            ) {
                val snap = messageSnapshot()
                castSpellByName("Imposter Mech")
                drain("8lf5f-cast", prefer = "Grizzly Bears", accept = copy)
                state("8lf5f-cast")
                val mech = human.getZone(ZoneType.Battlefield).cards.single { !it.isLand && it.name != "Craw Wurm" }
                note(
                    "8lf5f",
                    "mech name=${mech.name} creature=${mech.isCreature} crew=${mech.hasKeyword("Crew")} offers=${describeOffers()}",
                )
                val crewed =
                    runCatching {
                        activateAbility(mech.name, 0)
                        if (pendingPrompt()?.hasPayCostsReq() == true) answerOnce("8lf5f-crew", prefer = "Craw Wurm")
                    }
                dumpSince("8lf5f", snap)
                state("8lf5f-crew")
                note("8lf5f", "crew result=${crewed.exceptionOrNull()?.let { "${it::class.simpleName}: ${it.message}" } ?: "ok"}")
                withClue("crew activation does not fail") { crewed.exceptionOrNull()?.message shouldBe null }
                withClue("the crew cost taps Craw Wurm") { bf("Craw Wurm").single().isTapped shouldBe true }
            }
        }

        // leyline-ephsy: Cosmic Cube's attack trigger and a top-four look.
        session(
            "ephsy cosmic cube casts a creature from the top six on attack",
            responseMode = HeadlessResponseMode.PolicyVisible,
            turns = 2,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Cosmic Cube;Craw Wurm
                humanlibrary=Island;Island;Grizzly Bears;Island;Island;Island;Island;Island
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            advanceToCombat()
            val snap = messageSnapshot()
            declareAttackers(listOf(human.battlefield.iid("Craw Wurm")))
            drain("ephsy-cube", prefer = "Grizzly Bears", steps = 20)
            dumpSince("ephsy-cube", snap)
            state("ephsy-cube")
            val shown =
                messagesSince(snap).count { !it.hasGameStateMessage() && it.toString().contains("Grizzly") || it.hasSelectNReq() }
            note("ephsy-cube", "prompts naming or selecting cards=$shown")
            withClue("Grizzly Bears was cast free from among the top six") { bf("Grizzly Bears").size shouldBe 1 }
        }

        session(
            "ephsy cosmic cube shows its candidates when two spells qualify",
            responseMode = HeadlessResponseMode.PolicyVisible,
            turns = 2,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Cosmic Cube;Craw Wurm
                humanlibrary=Island;Hill Giant;Grizzly Bears;Island;Island;Island;Island;Island
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            advanceToCombat()
            val snap = messageSnapshot()
            declareAttackers(listOf(human.battlefield.iid("Craw Wurm")))
            drain("ephsy-cube2", prefer = "Grizzly Bears", steps = 6)
            dumpSince("ephsy-cube2", snap)
            state("ephsy-cube2")
            val choices =
                messagesSince(snap).filter {
                    it.hasSelectNReq() ||
                        it.hasGroupReq() ||
                        it.hasSearchReq() ||
                        it.hasSelectTargetsReq()
                }
            note("ephsy-cube2", "card-choice prompts=${choices.size} bf=${names(human, ZoneType.Battlefield)}")
            withClue("the player chooses among the qualifying spells") { choices.size shouldBe 1 }
            withClue("the chosen spell is cast") { bf("Grizzly Bears").size shouldBe 1 }
        }

        session(
            "ephsy impulse looks at the top four and takes one",
            responseMode = HeadlessResponseMode.PolicyVisible,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Impulse
                humanbattlefield=Island;Island
                humanlibrary=Island;Island;Grizzly Bears;Island;Island;Island
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val snap = messageSnapshot()
            castSpellByName("Impulse")
            drain("ephsy-impulse", prefer = "Grizzly Bears")
            dumpSince("ephsy-impulse", snap)
            state("ephsy-impulse")
            names(human, ZoneType.Hand) shouldBe listOf("Grizzly Bears")
            human.getZone(ZoneType.Library).size() shouldBe 5
        }

        // leyline-wflf1: Miirym copies a Roaming Throne that chose Dragon.
        session(
            "wflf1 miirym copies roaming throne that chose dragon",
            responseMode = HeadlessResponseMode.PolicyVisible,
            allowPromptOptionGaps = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Roaming Throne
                humanbattlefield=Miirym, Sentinel Wyrm;Mountain;Mountain;Mountain;Mountain
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val snap = messageSnapshot()
            val result =
                runCatching {
                    castSpellByName("Roaming Throne")
                    drain("wflf1", subtype = "Dragon", steps = 20)
                }
            dumpSince("wflf1", snap)
            state("wflf1")
            val thrones = bf("Roaming Throne")
            note(
                "wflf1",
                "thrones=${thrones.map {
                    "${if (it.isToken) "token" else "card"}:${it.chosenType}"
                }} error=${result.exceptionOrNull()?.message}",
            )
            withClue("no failure") { result.exceptionOrNull()?.message shouldBe null }
            isGameOver() shouldBe false
            withClue("Throne's own doubling makes Miirym trigger twice: original plus two tokens") { thrones.size shouldBe 3 }
            thrones.all { it.chosenType.isNotEmpty() } shouldBe true
        }

        // leyline-6nxqq: Liberator lets its controller cast colorless Omnath, Locus of the Void on the opponent's turn.
        session(
            "6nxqq liberator flashes in omnath locus of the void on the opponent's turn",
            responseMode = HeadlessResponseMode.PolicyVisible,
            turns = 2,
            puzzle =
                """
                ActivePlayer=AI
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Omnath, Locus of the Void
                humanbattlefield=Liberator, Urza's Battlethopter;${lands("Wastes", 7)}
                humanlibrary=Wastes;Wastes;Wastes
                aibattlefield=Forest
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            var offered = false
            var step = 0
            while (step++ < 12) {
                if (!isAiTurn() || isGameOver()) break
                val omnath = human.getZone(ZoneType.Hand).cards.firstOrNull { it.name == "Omnath, Locus of the Void" } ?: break
                note("6nxqq", "phase=${phase()} offers=${describeOffers()}")
                if (offers().any { it.actionType == ActionType.Cast && it.instanceId == bridge.instanceId(omnath) }) {
                    offered = true
                    castOffered("6nxqq", "Omnath, Locus of the Void")
                    drain("6nxqq")
                    break
                }
                passPriority()
            }
            state("6nxqq")
            withClue("Omnath is offered on the opponent's turn") { offered shouldBe true }
            bf("Omnath, Locus of the Void").size shouldBe 1
        }

        // leyline-7umzf: Jin-Gitaxias plus five Twinning Staffs copy Tunnel Vision six times.
        session(
            "7umzf tunnel vision with jin-gitaxias and five twinning staffs resolves all seven",
            responseMode = HeadlessResponseMode.PolicyVisible,
            timeout = 6.minutes,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Tunnel Vision
                humanbattlefield=Jin-Gitaxias, Progress Tyrant;${lands("Twinning Staff", 5)};${lands("Island", 6)}
                humanlibrary=Island;Island;Island
                ailibrary=Forest;Forest;Grizzly Bears;Forest;Forest;Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val snap = messageSnapshot()
            val result =
                runCatching {
                    castSpellByName("Tunnel Vision")
                    drain("7umzf", prefer = ai.name, steps = 80)
                }
            dumpSince("7umzf", snap)
            state("7umzf")
            val names = messagesSince(snap).count { it.hasStringInputReq() }
            note(
                "7umzf",
                "namePrompts=$names aiLibTop=${ai.getZone(
                    ZoneType.Library,
                ).cards.firstOrNull()?.name} aiGy=${names(ai, ZoneType.Graveyard)} error=${result.exceptionOrNull()?.message}",
            )
            withClue("no failure") { result.exceptionOrNull()?.message shouldBe null }
            isGameOver() shouldBe false
            game().stack.size() shouldBe 0
            withClue("each of the seven spells asks for a name") { names shouldBe 7 }
            ai
                .getZone(ZoneType.Library)
                .cards
                .first()
                .name shouldBe "Grizzly Bears"
        }

        // leyline-govb4: the player's own 64 Scute Swarms double on one land drop.
        session(
            "govb4 sixty-four scute swarms double on a land drop",
            responseMode = HeadlessResponseMode.PolicyVisible,
            timeout = 10.minutes,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Forest
                humanbattlefield=${scuteBoard(64)};${lands("Forest", 6)}
                humanlibrary=Forest;Forest;Forest
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val started = System.nanoTime()
            val result =
                runCatching {
                    playLand("Forest")
                    var i = 0
                    while (i++ < 200 && !isGameOver() && game().stack.size() > 0) answerOnce("govb4")
                }
            val seconds = (System.nanoTime() - started) / 1_000_000_000.0
            state("govb4")
            note("govb4", "seconds=$seconds scutes=${bf("Scute Swarm").size} error=${result.exceptionOrNull()?.message}")
            withClue("no failure") { result.exceptionOrNull()?.message shouldBe null }
            isGameOver() shouldBe false
            bf("Scute Swarm").size shouldBe 128
        }

        // leyline-m9hl0: an opponent's Smothering Tithe triggers on draws only, not on battlefield entries.
        session(
            "m9hl0 opponent's smothering tithe ignores the player's land and creature",
            responseMode = HeadlessResponseMode.PolicyVisible,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Forest;Grizzly Bears
                humanbattlefield=Forest
                humanlibrary=Forest;Forest;Forest
                aibattlefield=Smothering Tithe
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val snap = messageSnapshot()
            playLand("Forest")
            castSpellByName("Grizzly Bears")
            drain("m9hl0")
            dumpSince("m9hl0", snap)
            state("m9hl0")
            val titheTriggers = game().stack.size() + names(ai, ZoneType.Battlefield).count { it == "Treasure" }
            note("m9hl0", "treasures=${names(ai, ZoneType.Battlefield).count { it == "Treasure" }}")
            bf("Grizzly Bears").size shouldBe 1
            withClue("no Tithe trigger from entering permanents") { titheTriggers shouldBe 0 }
        }

        // leyline-os1px: Jace, Reality Sculptor's +1 (Empower Jace X) creates a Jace token when no token Jace exists.
        session(
            "os1px empower jace creates a jace token when only a nontoken jace is in play",
            responseMode = HeadlessResponseMode.PolicyVisible,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Jace, Reality Sculptor|Counters:LOYALTY=5;Island;Island;Island
                humanlibrary=Island;Island;Island
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            note("os1px", "offers=${describeOffers()}")
            activateAbility("Jace, Reality Sculptor", 0)
            drain("os1px")
            state("os1px")
            val tokens = human.getZone(ZoneType.Battlefield).cards.filter { it.isToken && it.isPlaneswalker }
            note("os1px", "tokens=${tokens.map { "${it.name} loyalty=${it.getCounters(CounterEnumType.LOYALTY)}" }}")
            assertSoftly {
                tokens.size shouldBe 1
                tokens.single().getCounters(CounterEnumType.LOYALTY) shouldBe 3
                bf("Jace, Reality Sculptor").single().getCounters(CounterEnumType.LOYALTY) shouldBe 6
            }
        }

        // leyline-lqygd: a card name submitted after the choice deadline must not end the game.
        session(
            "lqygd cranial extraction name answered after the deadline keeps the game alive",
            responseMode = HeadlessResponseMode.PolicyVisible,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Cranial Extraction
                humanbattlefield=Swamp;Swamp;Swamp;Swamp
                humanlibrary=Swamp;Swamp;Swamp
                aihand=Grizzly Bears
                ailibrary=Forest;Grizzly Bears;Forest
                """.trimIndent(),
        ) {
            bridge.actionBridge(SeatId(1)).setTimeoutMs(1_500)
            val result =
                runCatching {
                    castSpellByName("Cranial Extraction")
                    var step = 0
                    while (step++ < 6) {
                        if (pendingPrompt()?.hasStringInputReq() == true) break
                        answerOnce("lqygd", prefer = ai.name)
                    }
                    note("lqygd", "name prompt pending=${pendingPrompt()?.hasStringInputReq()}")
                    delay(3_000)
                    respondToCardName("Grizzly Bears")
                    drain("lqygd")
                }
            state("lqygd")
            note(
                "lqygd",
                "error=${result.exceptionOrNull()?.let { "${it::class.simpleName}: ${it.message}" }} aiHand=${names(
                    ai,
                    ZoneType.Hand,
                )} aiExile=${names(ai, ZoneType.Exile)}",
            )
            withClue("an expired name choice does not end the game") { isGameOver() shouldBe false }
            result.exceptionOrNull()?.message shouldBe null
        }
    })

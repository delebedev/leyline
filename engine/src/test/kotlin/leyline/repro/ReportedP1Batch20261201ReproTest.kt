package leyline.repro

import forge.game.zone.ZoneType
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.tooling.headless.HeadlessResponseMode
import leyline.tooling.headless.MatchFlowHarness
import leyline.tooling.headless.ScriptedAction
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

private fun note(
    tag: String,
    text: String,
) = println("REPRO[$tag] $text")

private fun describe(m: GREToClientMessage): String = "${m.type.name} ${m.toString().replace("\n", " ")}".take(700)

private fun MatchFlowHarness.safeName(iid: Int) = cardByIid(iid)?.name ?: "iid$iid"

/** Answers whatever the pending prompt is with its first legal option; passes priority otherwise. */
private fun MatchFlowHarness.answerFirst(
    tag: String,
    target: Int? = null,
    choiceIndex: Int = 0,
): Boolean {
    val last = pendingPrompt() ?: return false
    note(tag, "prompt ${describe(last)}")
    when {
        last.hasSelectTargetsReq() -> {
            val ids =
                last.selectTargetsReq.targetsList
                    .first()
                    .targetsList
                    .map { it.targetInstanceId }
            selectTargets(listOf(target?.takeIf { it in ids } ?: ids.first()))
        }
        last.hasSelectNReq() -> {
            val ids = last.selectNReq.idsList.map { it.toInt() }
            respondToSelectN(listOf(ids[choiceIndex.coerceAtMost(ids.lastIndex)]))
        }
        last.hasOptionalActionMessage() -> respondToOptionalAction(true)
        last.hasCastingTimeOptionsReq() -> {
            val modal =
                last.castingTimeOptionsReq.castingTimeOptionReqList
                    .first()
                    .modalReq
            val grps = modal.modalOptionsList.map { it.grpId }
            respondModalChoice(listOf(grps[choiceIndex.coerceAtMost(grps.lastIndex)]))
        }
        else -> {
            if (game().stack.size() == 0) return false
            passPriority()
        }
    }
    return true
}

class ReportedP1Batch20261201ReproTest :
    SessionTest({
        // leyline-iexie: Mercurial Transformation (Animate RemoveAllAbilities -> GenericChoice Frog/Octopus -> Animate).
        data class Mercurial(
            val tag: String,
            val targetAi: Boolean,
            val choiceIndex: Int,
            val power: Int,
        )
        for (case in listOf(
            Mercurial("opponent serra angel -> first choice", true, 0, 1),
            Mercurial("opponent serra angel -> second choice", true, 1, 4),
            Mercurial("own serra angel -> first choice", false, 0, 1),
        )) {
            session(
                "iexie mercurial transformation on ${case.tag}",
                responseMode = HeadlessResponseMode.PolicyVisible,
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=Mercurial Transformation
                    humanbattlefield=Island;Island;Serra Angel
                    humanlibrary=Island;Island;Island
                    aibattlefield=Serra Angel
                    ailibrary=Forest;Forest;Forest
                    """.trimIndent(),
            ) {
                val owner = if (case.targetAi) ai else human
                val angel = owner.getZone(ZoneType.Battlefield).cards.single { it.name == "Serra Angel" }
                val angelIid = bridge.instanceId(angel)
                val outcome =
                    runCatching {
                        castSpellByName("Mercurial Transformation")
                        var step = 0
                        while (step++ < 12 && !isGameOver() && answerFirst("iexie", angelIid, case.choiceIndex)) Unit
                    }
                val moved = owner.getZone(ZoneType.Battlefield).cards.single { it.id == angel.id }
                note(
                    "iexie",
                    "${case.tag}: result=${outcome.exceptionOrNull()?.let { "${it::class.simpleName}: ${it.message}" } ?: "ok"} " +
                        "over=${isGameOver()} stack=${game().stack.size()} angel=${moved.netPower}/${moved.netToughness} " +
                        "types=${moved.type} flying=${moved.hasKeyword(
                            "Flying",
                        )} gy=${human.getZone(ZoneType.Graveyard).cards.map { it.name }}",
                )
                withClue("resolution does not fail") { outcome.exceptionOrNull()?.message shouldBe null }
                withClue("game continues") { isGameOver() shouldBe false }
                withClue("stack empties") { game().stack.size() shouldBe 0 }
                withClue("spell is in the graveyard") {
                    human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldBe listOf("Mercurial Transformation")
                }
                withClue("target lost flying") { moved.hasKeyword("Flying") shouldBe false }
                withClue("target has the chosen base power") { moved.netPower shouldBe case.power }
            }
        }

        // leyline-tbn3u: opponent's cast cards and the viewer's own off-turn draws carry identity in the viewer's state that turn.
        session(
            "tbn3u opponent casts and the viewer's off-turn draws are identified on that turn",
            responseMode = HeadlessResponseMode.PolicyVisible,
            turns = 3,
            aiScript =
                listOf(
                    ScriptedAction.CastSpell("Grizzly Bears"),
                    ScriptedAction.CastSpell("Vision Skeins"),
                    ScriptedAction.PassPriority,
                ),
            puzzle =
                """
                ActivePlayer=AI
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Island
                humanlibrary=Hill Giant;Craw Wurm;Island;Island;Island
                aihand=Grizzly Bears;Vision Skeins
                aibattlefield=Forest;Forest;Island;Island
                ailibrary=Forest;Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val startTurn = turn()
            // The scripted AI acts before the first viewer decision, so read the whole viewer stream.
            val snap = 0
            passUntil(maxPasses = 40) {
                ai.getZone(ZoneType.Graveyard).cards.any { it.name == "Vision Skeins" } && game().stack.size() == 0
            }
            val gsms = gameStateMessagesSince(snap)
            gsms.forEach { g ->
                note(
                    "tbn3u",
                    "gs=${g.gameStateId} ${g.type} turn=${g.turnInfo.turnNumber} ${g.turnInfo.phase}/${g.turnInfo.step} " +
                        "zones=${g.zonesList.filter {
                            it.zoneId in
                                listOf(
                                    ZoneIds.STACK,
                                    ZoneIds.P1_HAND,
                                    ZoneIds.P2_HAND,
                                )
                        }.map { "${it.zoneId}:${it.objectInstanceIdsList}" }} " +
                        "objs=${g.gameObjectsList.map { "${it.instanceId}@${it.zoneId}:g${it.grpId}" }}",
                )
            }
            val hand = accumulator.zones[ZoneIds.P1_HAND]?.objectInstanceIdsList.orEmpty()
            val handView = hand.map { iid -> "${safeName(iid)}:g${accumulator.objects[iid]?.grpId ?: -1}" }
            val stackSeen =
                gsms
                    .flatMap { it.gameObjectsList }
                    .filter { it.zoneId == ZoneIds.STACK }
                    .map {
                        "${safeName(
                            it.instanceId,
                        )}:g${it.grpId}"
                    }.toSet()
            note("tbn3u", "turn=$startTurn->${turn()} phase=${phase()} viewerHand=$handView stackSeen=$stackSeen")
            note(
                "tbn3u",
                "forgeHumanHand=${human.getZone(
                    ZoneType.Hand,
                ).cards.map { it.name }} aiBf=${ai.getZone(ZoneType.Battlefield).cards.map { it.name }} " +
                    "aiGy=${ai.getZone(ZoneType.Graveyard).cards.map { it.name }}",
            )
            withClue("still the AI's turn") { turn() shouldBe startTurn }
            withClue("AI resolved Vision Skeins") {
                ai.getZone(ZoneType.Graveyard).cards.map { it.name } shouldBe listOf("Vision Skeins")
            }
            withClue("the viewer's hand objects are identified during the opponent's turn") {
                handView.filter { it.endsWith(":g0") || it.endsWith(":g-1") }.shouldBeEmpty()
            }
            withClue("the opponent's spells appeared on the stack with identity") {
                listOf("Grizzly Bears", "Vision Skeins").forEach { name ->
                    withClue(name) { stackSeen.any { it.startsWith("$name:g") && !it.endsWith(":g0") } shouldBe true }
                }
            }
        }

        // leyline-3zzk5 / leyline-2lh0b: the viewer's own face-down creature keeps its face-down projection while attacks are declared.
        data class FaceDown(
            val tag: String,
            val battlefield: String,
            val hand: String,
            val library: String,
            val cloakFirst: Boolean,
        )
        for (case in listOf(
            FaceDown("plains face down", "Plains|FaceDown;Swamp", "", "Island;Island;Island", cloakFirst = false),
            FaceDown(
                "grey host reinforcements face down",
                "Grey Host Reinforcements|FaceDown;Swamp",
                "",
                "Island;Island;Island",
                cloakFirst = false,
            ),
            FaceDown(
                "cryptic coat cloaks a plains",
                "Island;Island;Island;Swamp",
                "Cryptic Coat",
                "Plains;Island;Island;Island;Island",
                cloakFirst = true,
            ),
            FaceDown(
                "cryptic coat cloaks grey host reinforcements",
                "Island;Island;Island;Swamp",
                "Cryptic Coat",
                "Grey Host Reinforcements;Island;Island;Island;Island",
                cloakFirst = true,
            ),
        )) {
            session(
                "3zzk5 ${case.tag} stays face down through attack declaration",
                responseMode = HeadlessResponseMode.PolicyVisible,
                turns = 4,
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=${case.hand}
                    humanbattlefield=${case.battlefield}
                    humanlibrary=${case.library}
                    ailibrary=Forest;Forest;Forest;Forest
                    """.trimIndent(),
            ) {
                if (case.cloakFirst) {
                    castSpellByName("Cryptic Coat")
                    var step = 0
                    while (step++ < 10 && !isGameOver() && answerFirst("3zzk5-cast")) Unit
                    passUntilTurn(3, maxPasses = 60)
                    advanceToMain1()
                }
                val card = human.getZone(ZoneType.Battlefield).cards.single { it.isFaceDown }
                val iid = bridge.instanceId(card)
                note(
                    "3zzk5",
                    "${case.tag}: faceDown=${card.isFaceDown} cloaked=${card.isCloaked} turn=${turn()} phase=${phase()} " +
                        "prompt=${pendingPrompt()?.type}",
                )
                val snap = messageSnapshot()
                advanceToCombat()
                val beforeSubmit = messagesSince(snap).size
                val declared = runCatching { declareAttackers(listOf(iid)) }
                val trail =
                    messagesSince(snap).mapIndexedNotNull { index, message ->
                        if (!message.hasGameStateMessage()) return@mapIndexedNotNull null
                        val obj =
                            message.gameStateMessage.gameObjectsList.firstOrNull { it.instanceId == iid }
                                ?: return@mapIndexedNotNull null
                        Triple(index < beforeSubmit, message.gameStateMessage.gameStateId, obj)
                    }
                trail.forEach { (pre, gs, obj) ->
                    note(
                        "3zzk5",
                        "${case.tag} ${if (pre) "pre" else "post"}-submit gs=$gs facedown=${obj.isFacedown} overlay=${obj.overlayGrpId} " +
                            "name=${obj.name} types=${obj.cardTypesList} sub=${obj.subtypesList} super=${obj.superTypesList} " +
                            "pt=${obj.power.value}/${obj.toughness.value} abil=${obj.uniqueAbilitiesList.map { it.grpId }}",
                    )
                }
                note(
                    "3zzk5",
                    "${case.tag} declare=${declared.exceptionOrNull()?.message ?: "ok"} forgeFaceDown=${card.isFaceDown} " +
                        "attacking=${game().combat?.isAttacking(card)}",
                )
                val leaked =
                    trail
                        .filter { (_, _, obj) -> !obj.isFacedown }
                        .map { (pre, gs, obj) -> "gs$gs pre=$pre name=${obj.name} types=${obj.cardTypesList}" }
                withClue("Forge keeps the card face down") { card.isFaceDown shouldBe true }
                withClue("every viewer projection of the face-down creature stays face down: $leaked") { leaked.shouldBeEmpty() }
            }
        }
    })

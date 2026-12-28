package leyline.behavior.cards

import forge.game.ability.ApiType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.isTriggerOrder
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.IdType
import wotc.mtgo.gre.external.messaging.Messages.OptionContext
import wotc.mtgo.gre.external.messaging.Messages.OrderingType
import wotc.mtgo.gre.external.messaging.Messages.SelectionContext
import wotc.mtgo.gre.external.messaging.Messages.SelectionListType
import wotc.mtgo.gre.external.messaging.Messages.Visibility

/**
 * A player orders their own simultaneous triggered abilities (CR 603.3b): one pick at a
 * time, each pick going onto the stack beneath the abilities still to be ordered.
 */
class SimultaneousTriggerOrderTest :
    SessionTest({
        fun puzzle(
            battlefield: String,
            hand: String = "Grizzly Bears",
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$hand
            humanbattlefield=Forest;Forest;Forest;$battlefield
            humanlibrary=Forest;Forest;Forest;Forest
            aibattlefield=Soul Warden
            ailibrary=Forest;Forest;Forest;Forest
            """.trimIndent()

        val wardenAndOrator = "Soul Warden;Impassioned Orator"

        fun MatchFlowHarness.castUntilTriggerOrder(card: String = "Grizzly Bears"): GREToClientMessage {
            val start = messageSnapshot()
            castSpellByName(card) shouldBe true
            passUntil(maxPasses = 5) { messagesSince(start).any { it.isTriggerOrder() } } shouldBe true
            return messagesSince(start).last { it.isTriggerOrder() }
        }

        /** The host card of each Pending ability the request offers, by the request's ids. */
        fun MatchFlowHarness.hostsOf(
            request: GREToClientMessage,
            since: Int,
        ): Map<Int, String> {
            val objects = messagesSince(since).filter { it.hasGameStateMessage() }.flatMap { it.gameStateMessage.gameObjectsList }
            return request.selectNReq.idsList.associateWith { id ->
                val parent = objects.last { it.instanceId == id }.parentId
                game().cardsInGame.single { bridge.instanceId(it) == parent }.name
            }
        }

        /** Names of the human's triggered abilities' hosts on the stack, top first. */
        fun MatchFlowHarness.stackHosts(): List<String> =
            game().stack.filter { it.isTrigger && it.activatingPlayer == human }.map { it.sourceCard.name }

        session(
            "two different simultaneous triggers ask for an order over the Pending abilities",
            puzzle = puzzle(wardenAndOrator),
            fullControl = true,
        ) {
            val start = messageSnapshot()
            val request = castUntilTriggerOrder()
            val messages = messagesSince(start)
            val state = messages[messages.indexOf(request) - 1]
            val req = request.selectNReq
            assertSoftly {
                // protocol: SelectNReq.trigger-order
                req.context shouldBe SelectionContext.TriggeredAbility_c799
                req.optionContext shouldBe OptionContext.Stacking
                req.listType shouldBe SelectionListType.Dynamic
                req.idType shouldBe IdType.InstanceId_ab2c
                req.minSel shouldBe 1
                req.maxSel shouldBe 2
                req.sourceId shouldBe 0
                request.prompt.promptId shouldBe PromptIds.ORDER_TRIGGERED_ABILITIES
                request.prompt.parametersCount shouldBe 0
                state.hasGameStateMessage() shouldBe true
                state.gameStateMessage.gameStateId shouldBe request.gameStateId
                state.gameStateMessage.zonesList
                    .single { it.zoneId == ZoneIds.PENDING }
                    .objectInstanceIdsList shouldContainExactlyInAnyOrder req.idsList
                hostsOf(request, start).values shouldContainExactlyInAnyOrder listOf("Soul Warden", "Impassioned Orator")
            }
        }

        session(
            "a land and its landfall observer have distinct live parents while ordering triggers",
            puzzle = puzzle("Kazandu Nectarpot", "Blossoming Sands"),
            fullControl = true,
        ) {
            val start = messageSnapshot()
            playLand("Blossoming Sands") shouldBe true
            passUntil(maxPasses = 5) { messagesSince(start).any { it.isTriggerOrder() } } shouldBe true
            val request = messagesSince(start).last { it.isTriggerOrder() }
            val hosts = hostsOf(request, start)
            hosts.values shouldContainExactlyInAnyOrder listOf("Blossoming Sands", "Kazandu Nectarpot")
            val sandsAbility = hosts.entries.single { it.value == "Blossoming Sands" }.key
            respondToSelectN(listOf(sandsAbility))
            passUntil(maxPasses = 3) { stackHosts().size == 2 } shouldBe true
            assertSoftly {
                hostsOf(request, start) shouldBe hosts
                assertAnnouncedOnceWithOneId(start, hosts.keys)
                // protocol: Ability.zone
                assertPublicMembersOf(start, ZoneIds.PENDING, hosts.keys)
                assertPublicMembersOf(start, ZoneIds.STACK, hosts.keys)
            }
            val sands = bridge.instanceId(human.getZone(ZoneType.Battlefield).cards.single { it.name == "Blossoming Sands" })
            assertSoftly {
                passUntil(maxPasses = 6) { game().stack.isEmpty } shouldBe true
                val rows = messagesSince(start).filter { it.hasGameStateMessage() }.flatMap { it.gameStateMessage.annotationsList }
                for (type in listOf(AnnotationType.AbilityInstanceCreated, AnnotationType.AbilityInstanceDeleted)) {
                    withClue("$type names the land on the battlefield") {
                        rows.filter { type in it.typeList && sandsAbility in it.affectedIdsList }.map { it.affectorId } shouldBe
                            listOf(sands)
                    }
                }
            }
        }

        for (picked in listOf("Soul Warden", "Impassioned Orator")) {
            session(
                "picking $picked puts it on the stack beneath the other trigger",
                puzzle = puzzle(wardenAndOrator),
                fullControl = true,
            ) {
                val start = messageSnapshot()
                val request = castUntilTriggerOrder()
                val hosts = hostsOf(request, start)
                respondToSelectN(listOf(hosts.entries.single { it.value == picked }.key))
                passUntil(maxPasses = 3) { stackHosts().size == 2 } shouldBe true
                val other = hosts.values.single { it != picked }
                assertSoftly {
                    stackHosts() shouldContainExactly listOf(other, picked)
                    withClue("two abilities need one question") { messagesSince(start).count { it.isTriggerOrder() } shouldBe 1 }
                    assertAnnouncedOnceWithOneId(start, hosts.keys)
                    assertTriggeringObjectOnStack(start, hosts.keys)
                }
            }
        }

        session(
            "three triggers ask twice, over the abilities still to be ordered",
            puzzleFile = "data/puzzles/three-trigger-order.pzl",
            fullControl = true,
        ) {
            val start = messageSnapshot()
            val first = castUntilTriggerOrder("Elvish Visionary")
            val hosts = hostsOf(first, start)
            hosts.values shouldContainExactlyInAnyOrder listOf("Soul Warden", "Impassioned Orator", "Elvish Visionary")
            val byHost = hosts.entries.associate { (id, host) -> host to id }
            val afterFirst = messageSnapshot()
            // protocol: SelectNReq.trigger-order-pick. Each pick goes beneath the abilities still to be ordered.
            respondToSelectN(listOf(byHost.getValue("Elvish Visionary")))
            passUntil(maxPasses = 3) { messagesSince(afterFirst).any { it.isTriggerOrder() } } shouldBe true
            val second = messagesSince(afterFirst).last { it.isTriggerOrder() }
            assertSoftly {
                second.selectNReq.idsList shouldContainExactlyInAnyOrder
                    listOf(byHost.getValue("Soul Warden"), byHost.getValue("Impassioned Orator"))
                second.selectNReq.maxSel shouldBe 2
            }
            respondToSelectN(listOf(byHost.getValue("Impassioned Orator")))
            passUntil(maxPasses = 3) { stackHosts().size == 3 } shouldBe true
            assertSoftly {
                stackHosts() shouldContainExactly listOf("Soul Warden", "Impassioned Orator", "Elvish Visionary")
                messagesSince(start).count { it.isTriggerOrder() } shouldBe 2
                assertAnnouncedOnceWithOneId(start, hosts.keys)
            }
        }

        for (automatic in listOf(OrderingType.OrderArbitraryOnce, OrderingType.OrderArbitraryAlways)) {
            session(
                "the automatic answer ($automatic) lets the game order the triggers without further questions",
                puzzle = puzzle(wardenAndOrator, hand = "Elvish Visionary"),
                fullControl = true,
            ) {
                val start = messageSnapshot()
                val request = castUntilTriggerOrder("Elvish Visionary")
                // protocol: SelectNReq.trigger-order-arbitrary
                respondToTriggerOrderAutomatically(automatic)
                passUntil(maxPasses = 3) { stackHosts().size == 3 } shouldBe true
                assertSoftly {
                    messagesSince(start).count { it.isTriggerOrder() } shouldBe 1
                    assertAnnouncedOnceWithOneId(start, request.selectNReq.idsList.toSet())
                }
            }
        }

        // Battle cry pumps the Soldier tokens only when the token trigger resolves first.
        for (pick in 0..1) {
            session(
                "Hero of Bladehold's attack triggers resolve in the chosen order (pick ${pick + 1})",
                puzzleFile = "data/puzzles/hero-of-bladehold-trigger-order.pzl",
                fullControl = true,
            ) {
                passUntil(maxPasses = 10) { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
                val start = messageSnapshot()
                declareAttackers(
                    listOf(bridge.instanceId(human.getZone(ZoneType.Battlefield).cards.single { it.name == "Hero of Bladehold" })),
                )
                passUntil(maxPasses = 5) { messagesSince(start).any { it.isTriggerOrder() } } shouldBe true
                val request = messagesSince(start).last { it.isTriggerOrder() }
                val picked = request.selectNReq.getIds(pick)
                respondToSelectN(listOf(picked))
                passUntil(maxPasses = 3) { stackHosts().size == 2 } shouldBe true
                val top = game().stack.first()
                val stackIds =
                    messagesSince(start)
                        .filter { it.hasGameStateMessage() }
                        .flatMap { it.gameStateMessage.zonesList }
                        .last { it.zoneId == ZoneIds.STACK && it.objectInstanceIdsCount == 2 }
                        .objectInstanceIdsList
                passUntil(maxPasses = 10) { game().stack.isEmpty } shouldBe true
                val tokens = human.getZone(ZoneType.Battlefield).cards.filter { it.isToken }
                assertSoftly {
                    withClue("the picked ability goes beneath the other") { stackIds.last() shouldBe picked }
                    tokens.size shouldBe 2
                    tokens.maxOf { it.netPower } shouldBe if (top.spellAbility.api == ApiType.Token) 2 else 1
                    assertAnnouncedOnceWithOneId(start, request.selectNReq.idsList.toSet())
                }
            }
        }

        // The ordering tray labels each ability from its own definition, not the card's.
        session(
            "each of Hero of Bladehold's Pending abilities carries its own ability definition",
            puzzleFile = "data/puzzles/hero-of-bladehold-trigger-order.pzl",
            fullControl = true,
        ) {
            passUntil(maxPasses = 10) { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
            val heroId = bridge.instanceId(human.getZone(ZoneType.Battlefield).cards.single { it.name == "Hero of Bladehold" })
            val start = messageSnapshot()
            declareAttackers(listOf(heroId))
            passUntil(maxPasses = 5) { messagesSince(start).any { it.isTriggerOrder() } } shouldBe true
            val messages = messagesSince(start)
            val request = messages.last { it.isTriggerOrder() }
            val objects = messages[messages.indexOf(request) - 1].gameStateMessage.gameObjectsList
            val pending = request.selectNReq.idsList.map { id -> objects.single { it.instanceId == id } }
            val hero =
                allMessages.filter { it.hasGameStateMessage() }.flatMap { it.gameStateMessage.gameObjectsList }.last {
                    it.instanceId ==
                        heroId
                }
            // protocol: Ability.definition, Ability.identity-only
            assertSoftly {
                pending.map { it.grpId }.distinct().size shouldBe 2
                for (ability in pending) {
                    hero.uniqueAbilitiesList.map { it.grpId } shouldContain ability.grpId
                    ability.zoneId shouldBe ZoneIds.PENDING
                    ability.objectSourceGrpId shouldBe hero.grpId
                    ability.parentId shouldBe heroId
                    ability.uniqueAbilitiesCount shouldBe 0
                    ability.cardTypesCount shouldBe 0
                    ability.overlayGrpId shouldBe 0
                }
            }
        }

        session(
            "a response naming several abilities places them in that order without another request",
            puzzleFile = "data/puzzles/three-trigger-order.pzl",
            fullControl = true,
        ) {
            val start = messageSnapshot()
            val request = castUntilTriggerOrder("Elvish Visionary")
            val byHost = hostsOf(request, start).entries.associate { (id, host) -> host to id }
            respondToSelectN(listOf(byHost.getValue("Soul Warden"), byHost.getValue("Elvish Visionary")))
            passUntil(maxPasses = 3) { stackHosts().size == 3 } shouldBe true
            assertSoftly {
                stackHosts() shouldContainExactly listOf("Impassioned Orator", "Elvish Visionary", "Soul Warden")
                messagesSince(start).count { it.isTriggerOrder() } shouldBe 1
                assertAnnouncedOnceWithOneId(start, byHost.values.toSet())
            }
        }

        session(
            "identical triggers that allow ordering duplicates are asked",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Opt
                humanbattlefield=Island;Arcane Bombardment;Arcane Bombardment
                humangraveyard=Opt
                humanlibrary=Island;Island;Island;Island
                ailibrary=Forest;Forest;Forest;Forest
                """.trimIndent(),
            fullControl = true,
        ) {
            val request = castUntilTriggerOrder("Opt")
            request.selectNReq.idsCount shouldBe 2
        }

        session(
            "an ordered ability waits in Pending while the one placed before it chooses targets",
            puzzle = puzzle("Soul Warden;Mountain", hand = "Flametongue Kavu"),
            fullControl = true,
        ) {
            val start = messageSnapshot()
            val request = castUntilTriggerOrder("Flametongue Kavu")
            val byHost = hostsOf(request, start).entries.associate { (id, host) -> host to id }
            respondToSelectN(listOf(byHost.getValue("Flametongue Kavu")))
            passUntil(maxPasses = 3) { allMessages.last().hasSelectTargetsReq() } shouldBe true
            val messages = messagesSince(start)
            val targeting = messages.last { it.hasSelectTargetsReq() }
            val state = messages.last { it.hasGameStateMessage() && it.gameStateMessage.gameStateId == targeting.gameStateId }
            withClue("Soul Warden's ability stays in Pending until Forge places it") {
                state.gameStateMessage.zonesList
                    .single { it.zoneId == ZoneIds.PENDING }
                    .objectInstanceIdsList shouldContainExactly listOf(byHost.getValue("Soul Warden"))
            }
            val target =
                targeting.selectTargetsReq.targetsList
                    .first()
                    .targetsList
                    .first()
                    .targetInstanceId
            selectTargets(listOf(target))
            passUntil(maxPasses = 3) { stackHosts().size == 2 } shouldBe true
            assertSoftly {
                stackHosts() shouldContainExactly listOf("Soul Warden", "Flametongue Kavu")
                assertAnnouncedOnceWithOneId(start, byHost.values.toSet())
            }
        }

        session(
            "an ordered ability that cannot be put on the stack is deleted from Pending",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Ravenous Chupacabra
                humanbattlefield=Swamp;Swamp;Swamp;Swamp;Soul Warden
                humanlibrary=Swamp;Swamp;Swamp;Swamp
                ailibrary=Forest;Forest;Forest;Forest
                """.trimIndent(),
            fullControl = true,
        ) {
            val start = messageSnapshot()
            val request = castUntilTriggerOrder("Ravenous Chupacabra")
            val byHost = hostsOf(request, start).entries.associate { (id, host) -> host to id }
            respondToSelectN(listOf(byHost.getValue("Soul Warden")))
            passUntil(maxPasses = 3) { stackHosts().isNotEmpty() } shouldBe true
            val states = messagesSince(start).filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
            val chupacabra = byHost.getValue("Ravenous Chupacabra")
            assertSoftly {
                stackHosts() shouldContainExactly listOf("Soul Warden")
                states.any { chupacabra in it.diffDeletedInstanceIdsList } shouldBe true
                states
                    .flatMap { it.annotationsList }
                    .any { AnnotationType.AbilityInstanceDeleted in it.typeList && chupacabra in it.affectedIdsList } shouldBe true
                states
                    .last { state -> state.zonesList.any { it.zoneId == ZoneIds.PENDING } }
                    .zonesList
                    .single { it.zoneId == ZoneIds.PENDING }
                    .objectInstanceIdsCount shouldBe 0
            }
        }

        session("identical triggers are not asked", puzzle = puzzle("Soul Warden;Soul Warden"), fullControl = true) {
            val start = messageSnapshot()
            castSpellByName("Grizzly Bears") shouldBe true
            assertSoftly {
                passUntil(maxPasses = 5) { stackHosts().size == 2 } shouldBe true
                messagesSince(start).count { it.isTriggerOrder() } shouldBe 0
            }
        }

        session("a single trigger is not asked", puzzle = puzzle("Soul Warden"), fullControl = true) {
            val start = messageSnapshot()
            castSpellByName("Grizzly Bears") shouldBe true
            assertSoftly {
                passUntil(maxPasses = 5) { stackHosts().size == 1 } shouldBe true
                messagesSince(start).count { it.isTriggerOrder() } shouldBe 0
            }
        }
    })

/** Each ability is a public object of [zoneId] and a listed member of it in the same state. */
private fun MatchFlowHarness.assertPublicMembersOf(
    since: Int,
    zoneId: Int,
    abilityIds: Set<Int>,
) {
    val states = messagesSince(since).filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
    for (id in abilityIds) {
        val published = states.filter { state -> state.gameObjectsList.any { it.instanceId == id && it.zoneId == zoneId } }
        withClue("ability $id is public and a member of zone $zoneId") {
            published.shouldNotBeEmpty()
            assertSoftly {
                published
                    .flatMap { it.gameObjectsList }
                    .filter { it.instanceId == id }
                    .map { it.visibility }
                    .distinct() shouldBe listOf(Visibility.Public)
                published
                    .first()
                    .zonesList
                    .single { it.zoneId == zoneId }
                    .objectInstanceIdsList shouldContain id
            }
        }
    }
}

/**
 * Each ordered ability is announced once, keeps its Pending instance ID on the stack, and
 * the Pending zone is empty once every ability is placed.
 */
private fun MatchFlowHarness.assertAnnouncedOnceWithOneId(
    since: Int,
    abilityIds: Set<Int>,
) {
    val messages = messagesSince(since)
    val states = messages.filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
    for (id in abilityIds) {
        withClue("ability $id is announced once") {
            states
                .flatMap {
                    it.annotationsList
                }.count { AnnotationType.AbilityInstanceCreated in it.typeList && id in it.affectedIdsList } shouldBe
                1
        }
        withClue("ability $id reaches the stack under its Pending ID") {
            states.flatMap { it.gameObjectsList }.any { it.instanceId == id && it.zoneId == ZoneIds.STACK } shouldBe true
        }
        withClue("ability $id has at most one TriggeringObject") {
            states
                .flatMap { it.persistentAnnotationsList }
                .filter { AnnotationType.TriggeringObject in it.typeList && it.affectorId == id }
                .map { it.id }
                .distinct()
                .size shouldBeLessThanOrEqual 1
        }
    }
    withClue("Pending is empty once the abilities are placed") {
        states
            .last { state -> state.zonesList.any { it.zoneId == ZoneIds.PENDING } }
            .zonesList
            .single { it.zoneId == ZoneIds.PENDING }
            .objectInstanceIdsCount shouldBe 0
    }
}

/** Each ability gets exactly one TriggeringObject, first sent in a GSM that has it on the stack. */
private fun MatchFlowHarness.assertTriggeringObjectOnStack(
    since: Int,
    abilityIds: Set<Int>,
) {
    val states = messagesSince(since).filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
    for (id in abilityIds) {
        val rows =
            states.flatMap { it.persistentAnnotationsList }.filter {
                AnnotationType.TriggeringObject in it.typeList &&
                    it.affectorId == id
            }
        withClue("ability $id has exactly one TriggeringObject") { rows.map { it.id }.distinct().size shouldBe 1 }
        val first = states.first { state -> state.persistentAnnotationsList.any { it.id == rows.first().id } }
        withClue("ability $id's TriggeringObject first appears with it on the stack") {
            first.zonesList.single { it.zoneId == ZoneIds.STACK }.objectInstanceIdsList shouldContain id
        }
    }
}

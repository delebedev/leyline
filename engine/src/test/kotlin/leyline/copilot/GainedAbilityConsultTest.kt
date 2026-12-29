package leyline.copilot

import forge.game.card.CounterEnumType
import forge.game.staticability.StaticAbilityMode
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.DevCheck
import leyline.bridge.types.EffectId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.game.annotations.AnnotationBuilder
import leyline.game.data.CardRepository
import leyline.game.data.ForgeCardRepository
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.SubType

/** Abilities Urza's Saga gives itself are there on a rebuilt board, as they are in the running game. */
class GainedAbilityConsultTest :
    SessionTest({
        fun board(
            hand: String,
            battlefield: String,
        ) = """
            [metadata]
            Name:Gained ability consult
            Goal:Survive
            Turns:8
            Difficulty:Tutorial
            Description:Use an ability the Saga has gained.
            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$hand
            humanbattlefield=$battlefield
            humanlibrary=Forest;Forest;Forest;Forest
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        val goblins = "Expedition Map;Mountain;Raging Goblin|Id:9;Presence of Gond|AttachedTo:9"
        val puzzle = board("Urza's Saga;Raging Goblin", goblins)

        val manaAbility = "{T}: Add {C}."
        val constructAbility = "{2}, {T}: Create a 0/0 colorless Construct"

        val odinTrigger = 19443

        // A catalog without the Forge parameters of the triggers a card gives, only their hidden rows.
        fun withHiddenAbility(
            catalog: CardRepository,
            cardName: String,
            abilityId: Int,
        ): CardRepository =
            object : CardRepository by catalog {
                override fun findByGrpId(grpId: Int) =
                    catalog.findByGrpId(grpId)?.let { data ->
                        if (catalog.findNameByGrpId(grpId) == cardName) {
                            data.copy(
                                hiddenAbilityIds = listOf(abilityId to 0),
                                grantedTraitIds = emptyMap(),
                            )
                        } else {
                            data
                        }
                    }
            }

        fun <T> MatchFlowHarness.rebuilt(
            gsm: GameStateMessage,
            prompt: GREToClientMessage? = null,
            read: (HydratedSnapshot) -> T,
        ): T {
            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, bridge.cardRepository, prompt = prompt)
            return try {
                read(hydrated)
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        fun activated(hydrated: HydratedSnapshot): List<String> =
            checkNotNull(hydrated.bridge.getPlayer(SeatId(1)))
                .getZone(ZoneType.Battlefield)
                .cards
                .single { it.name == "Urza's Saga" }
                .spellAbilities
                .filter { it.isActivatedAbility }
                .map { it.toString().take(constructAbility.length) }

        fun reported(hydrated: HydratedSnapshot): List<Int> =
            hydrated.fidelity.features
                .filter { it.feature == "gained_abilities" && it.status == "approximated" }
                .flatMap { it.instanceIds }

        fun gained(
            permanent: Int,
            vararg abilityIds: Int,
        ) = abilityIds.mapIndexed { index, id ->
            AnnotationBuilder.addAbilityLayered(
                InstanceId(permanent),
                GrpId(id),
                EffectId(7001 + index),
                60,
                permanent,
                InstanceId(permanent),
            )
        }

        /** Plays the Saga and passes until its second chapter has resolved. */
        fun MatchFlowHarness.resolveTwoChapters() {
            playLand("Urza's Saga")
            passUntil(maxPasses = 60) { game().phaseHandler.turn == 3 && !game().stack.isEmpty }.shouldBeTrue()
            passUntil(maxPasses = 6) { game().stack.isEmpty }.shouldBeTrue()
        }

        session("A rebuilt Urza's Saga has the abilities its chapters gave it", puzzle = puzzle, fullControl = true) {
            playLand("Urza's Saga")
            passUntil(maxPasses = 6) { game().stack.isEmpty }.shouldBeTrue()
            val afterFirst = rebuilt(state(), read = ::activated)
            // A chapter still on the stack has its lore counter, but has given nothing yet.
            passUntil(maxPasses = 60) { game().phaseHandler.turn == 3 && !game().stack.isEmpty }.shouldBeTrue()
            val beforeSecond = rebuilt(state(), read = ::activated)
            passUntil(maxPasses = 6) { game().stack.isEmpty }.shouldBeTrue()
            val afterSecond = rebuilt(state(), read = ::activated)

            assertSoftly {
                afterFirst shouldBe listOf(manaAbility)
                beforeSecond shouldBe listOf(manaAbility)
                afterSecond shouldBe listOf(manaAbility, constructAbility)
            }
        }

        session("A state that names a Saga's gained abilities decides over its lore counters", puzzle = puzzle, fullControl = true) {
            resolveTwoChapters()
            val saga = human.getZone(ZoneType.Battlefield).cards.single { it.name == "Urza's Saga" }
            val sagaId = bridge.instanceId(saga)
            val (mana, construct) =
                saga.spellAbilities.filter { it.isActivatedAbility }.map {
                    checkNotNull(
                        bridge.resolveAbilityIdentity(saga, it),
                    ).abilityGrpId
                }

            fun board(
                lore: Int,
                vararg abilityIds: Int,
            ): GameStateMessage {
                saga.setCounters(CounterEnumType.LORE, lore)
                return state().toBuilder().addAllPersistentAnnotations(gained(sagaId, *abilityIds)).build()
            }

            fun read(gsm: GameStateMessage) = rebuilt(gsm) { activated(it) to reported(it) }

            assertSoftly {
                // One counter was removed after the second chapter resolved.
                read(board(1, mana, construct)) shouldBe (listOf(manaAbility, constructAbility) to emptyList())
                // The second chapter was countered.
                read(board(2, mana)) shouldBe (listOf(manaAbility) to emptyList())
                read(board(2)) shouldBe (listOf(manaAbility, constructAbility) to listOf(sagaId))
                // Only an offer says that the second chapter has resolved.
                val offer = Action.newBuilder().setInstanceId(sagaId).setAbilityGrpId(construct)
                val request = ActionsAvailableReq.newBuilder().addActions(offer)
                val prompt = GREToClientMessage.newBuilder().setActionsAvailableReq(request).build()
                val withoutActions = board(1).toBuilder().clearActions().build()
                rebuilt(withoutActions, prompt, ::activated) shouldBe listOf(manaAbility, constructAbility)
            }
        }

        session(
            "A rebuilt Urza's Saga gets Mountain mana and keeps its chapter grants under Blood Moon",
            puzzle = board("Raging Goblin", "Urza's Saga|Counters:LORE=2;Blood Moon;Mountain"),
        ) {
            val live = human.battlefield.card("Urza's Saga")
            val sagaId = human.battlefield.iid("Urza's Saga")
            val redMana = "{T}: Add {R}."
            val gsm = state()
            assertSoftly {
                live.manaAbilities.any { it.toString() == redMana } shouldBe true
                gsm.gameObjectsList.single { it.instanceId == sagaId }.subtypesList shouldBe listOf(SubType.Saga, SubType.Mountain)
                rebuilt(gsm) { hydrated ->
                    val saga =
                        checkNotNull(hydrated.bridge.getPlayer(SeatId(1))).getZone(ZoneType.Battlefield).cards.single {
                            it.name == "Urza's Saga"
                        }
                    activated(hydrated) to saga.hasChapter()
                } shouldBe (listOf(redMana, manaAbility, constructAbility) to false)
            }
        }

        for ((spoiler, saga) in listOf("Barbara Wright" to "Urza's Saga", "Dress Down" to "Summon: Primal Odin")) {
            session(
                "A rebuilt $saga is not given what $spoiler kept or took from it, and is reported",
                puzzle = board("Raging Goblin", "$saga|Counters:LORE=2;$spoiler;Mountain"),
                forgeCatalog = true,
            ) {
                rebuilt(state()) { hydrated ->
                    checkNotNull(hydrated.bridge.getPlayer(SeatId(1)))
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .single { it.name == saga }
                        .let { card ->
                            card.spellAbilities.count { it.isActivatedAbility } + card.triggers.count { !it.isChapter } to
                                reported(hydrated)
                        }
                } shouldBe (0 to listOf(human.battlefield.iid(saga)))
            }
        }

        session(
            "A rebuilt Urza's Saga with read ahead has what the state names or the prompt offers",
            puzzle = board("Raging Goblin", "Urza's Saga|Counters:LORE=2;Barbara Wright;Mountain"),
            forgeCatalog = true,
        ) {
            val saga = human.battlefield.iid("Urza's Saga")
            val card = human.getZone(ZoneType.Battlefield).cards.single { it.name == "Urza's Saga" }
            val (mana, construct) =
                checkNotNull(bridge.cardRepository.findByGrpId(bridge.resolveGrpId(card))).hiddenAbilityIds.map { it.first }
            val offer = Action.newBuilder().setInstanceId(saga).setAbilityGrpId(construct)
            val request = ActionsAvailableReq.newBuilder().addActions(offer)
            val prompt = GREToClientMessage.newBuilder().setActionsAvailableReq(request).build()
            val named = state().toBuilder().addAllPersistentAnnotations(gained(saga, mana, construct)).build()

            assertSoftly {
                rebuilt(named) { activated(it) to reported(it) } shouldBe (listOf(manaAbility, constructAbility) to emptyList())
                // Nothing says whether the first chapter was skipped.
                rebuilt(state(), prompt) { activated(it) to reported(it) } shouldBe (listOf(constructAbility) to listOf(saga))
            }
        }

        session(
            "A trigger the state names on a Saga proves its chapter too",
            puzzle = board("Raging Goblin", "Summon: Primal Odin|Counters:LORE=1;Mountain"),
            cardRepository = { withHiddenAbility(ForgeCardRepository.open(), "Summon: Primal Odin", odinTrigger) },
        ) {
            val odin = human.battlefield.iid("Summon: Primal Odin")

            fun read(gsm: GameStateMessage) =
                rebuilt(gsm) { hydrated ->
                    val cards = checkNotNull(hydrated.bridge.getPlayer(SeatId(1))).getZone(ZoneType.Battlefield).cards
                    cards.sumOf { rebuilt -> rebuilt.triggers.count { !it.isChapter } } to reported(hydrated)
                }

            assertSoftly {
                read(state()) shouldBe (0 to emptyList())
                read(state().toBuilder().addAllPersistentAnnotations(gained(odin, odinTrigger)).build()) shouldBe (1 to emptyList())
            }
        }

        session(
            "A rebuilt Urza's Saga keeps only its mana ability under Blood Sun",
            puzzle = board("Raging Goblin", "Urza's Saga|Counters:LORE=2;Blood Sun;Mountain"),
            forgeCatalog = true,
        ) {
            rebuilt(state(), read = ::activated) shouldBe listOf(manaAbility)
        }

        session(
            "A rebuilt Saga has what the later part of its chapter gave it",
            puzzle = board("Raging Goblin", "Victory of the Pyrohammer|Counters:LORE=1;Hill Giant"),
        ) {
            rebuilt(state()) { hydrated ->
                val cards = checkNotNull(hydrated.bridge.getPlayer(SeatId(1))).getZone(ZoneType.Battlefield).cards
                val saga = cards.single { it.name == "Victory of the Pyrohammer" }
                saga.staticAbilities.count { StaticAbilityMode.NoCleanupDamage in it.mode } to
                    cards.filter { it.name == "Hill Giant" }.map { it.damage }
            } shouldBe (1 to listOf(0))
        }

        session("A gained ability that is not rebuilt is reported", puzzle = puzzle) {
            val goblin = human.battlefield.iid("Raging Goblin")
            val tapForElf = bridge.materializeGrantedAbilityEntries().single().abilityGrpId

            fun lost(vararg abilityIds: Int): List<Int> =
                rebuilt(state().toBuilder().addAllPersistentAnnotations(gained(goblin, *abilityIds)).build(), read = ::reported)

            lost(tapForElf) shouldBe emptyList()
            lost(tapForElf, 999_999) shouldBe listOf(goblin)
        }

        session(
            "A trigger an Equipment gives is rebuilt with it and not reported",
            puzzle = board("Mountain", "Hill Giant|Id:5;Diamond Pick-Axe|AttachedTo:5"),
            forgeCatalog = true,
        ) {
            val giant = human.battlefield.iid("Hill Giant")
            val trigger = bridge.materializeGrantedAbilityEntries().single().abilityGrpId
            rebuilt(state().toBuilder().addAllPersistentAnnotations(gained(giant, trigger)).build(), read = ::reported) shouldBe emptyList()
        }

        val shapes =
            listOf<Pair<String, GameObjectInfo.Builder.() -> Unit>>(
                "token copy" to { setType(GameObjectType.Token).setIsCopy(true) },
                "face-down card" to { setIsFacedown(true) },
            )
        for ((shape, change) in shapes) {
            session(
                "Reading gained abilities looks up no catalog card for a rebuilt $shape",
                puzzle =
                    board("Mountain", "Raging Goblin|Id:9;Presence of Gond|AttachedTo:9;Hill Giant|Id:5;Presence of Gond|AttachedTo:5"),
                forgeCatalog = true,
            ) {
                val goblin = human.battlefield.iid("Raging Goblin")
                val giant = human.battlefield.iid("Hill Giant")
                val tapForElf =
                    bridge
                        .materializeGrantedAbilityEntries()
                        .map { it.abilityGrpId }
                        .distinct()
                        .single()

                /** The reported permanents when the giant is that; a lookup that finds nothing throws. */
                fun read(vararg named: Int): List<Int> {
                    val gsm = state().toBuilder()
                    gsm.gameObjectsBuilderList.single { it.instanceId == giant }.change()
                    named.forEach { gsm.addAllPersistentAnnotations(gained(it, tapForElf)) }
                    val (strict, strictPass) = DevCheck.strict to DevCheck.strictPass
                    DevCheck.init(strict = true, strictPass = strictPass)
                    return try {
                        rebuilt(gsm.build(), read = ::reported)
                    } finally {
                        DevCheck.init(strict = strict, strictPass = strictPass)
                    }
                }

                assertSoftly {
                    read(goblin) shouldBe emptyList()
                    read(goblin, giant) shouldBe emptyList()
                }
            }
        }
    })

package leyline.game.annotations

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.game.event.DestructionCause
import leyline.game.event.GameEvent
import leyline.game.event.Zone
import leyline.game.event.ZoneMove
import leyline.game.event.ZoneMoveCause
import leyline.game.mapping.ZoneIds
import leyline.game.state.InstanceIdRegistry
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

class ZoneMoveLedgerTest :
    FunSpec({
        tags(UnitTag)

        data class Case(
            val name: String,
            val from: Zone,
            val to: Zone,
            val expected: TransferCategory,
            val api: String? = null,
            val events: List<GameEvent> = emptyList(),
        )

        val cardId = ForgeCardId(42)
        val seat = SeatId(1)
        test("only cards randomized by the same operation into the same library lose their handoffs") {
            val first = move(cardId, Zone.Exile, Zone.Library, "Discover").copy(toSeat = seat)
            val second = first.copy(order = 1, cardId = ForgeCardId(43))
            val cause = checkNotNull(first.cause)
            assertSoftly {
                ZoneMoveLedger.randomizedReturns(listOf(first, second)) shouldBe setOf(0, 1)
                ZoneMoveLedger.randomizedReturns(listOf(first, second.copy(toSeat = SeatId(2)))).shouldBeEmpty()
                ZoneMoveLedger.randomizedReturns(listOf(first, second.copy(cause = cause.copy(abilityForgeId = 92)))).shouldBeEmpty()
                for (api in listOf("ChangeZone", "ChangeZoneAll")) {
                    val ordered = listOf(first, second).map { it.copy(cause = cause.copy(api = api)) }
                    ZoneMoveLedger.randomizedReturns(ordered).shouldBeEmpty()
                }
            }
        }

        val cases =
            listOf(
                Case("cast", Zone.Hand, Zone.Stack, TransferCategory.CastSpell, events = listOf(GameEvent.SpellCast(cardId, seat))),
                Case("cast before announcement", Zone.Graveyard, Zone.Stack, TransferCategory.CastSpell, api = "Draw"),
                Case(
                    "resolve",
                    Zone.Stack,
                    Zone.Battlefield,
                    TransferCategory.Resolve,
                    events = listOf(GameEvent.SpellResolved(cardId, false)),
                ),
                Case(
                    "play land",
                    Zone.Hand,
                    Zone.Battlefield,
                    TransferCategory.PlayLand,
                    events = listOf(GameEvent.LandPlayed(cardId, seat)),
                ),
                Case(
                    "play library land",
                    Zone.Library,
                    Zone.Battlefield,
                    TransferCategory.PlayLand,
                    events = listOf(GameEvent.LandPlayed(cardId, seat)),
                ),
                Case("put onto battlefield from hand", Zone.Hand, Zone.Battlefield, TransferCategory.Put, api = "ChangeZone"),
                Case(
                    "play graveyard land",
                    Zone.Graveyard,
                    Zone.Battlefield,
                    TransferCategory.PlayLand,
                    events = listOf(GameEvent.LandPlayed(cardId, seat)),
                ),
                Case(
                    "destroy",
                    Zone.Battlefield,
                    Zone.Graveyard,
                    TransferCategory.Destroy,
                    events = listOf(GameEvent.CardDestroyed(cardId, seat)),
                ),
                Case(
                    "lethal damage death",
                    Zone.Battlefield,
                    Zone.Graveyard,
                    TransferCategory.SbaDamage,
                    events = listOf(GameEvent.CardDestroyed(cardId, seat, destruction = DestructionCause.LethalDamage)),
                ),
                Case(
                    "deathtouch death",
                    Zone.Battlefield,
                    Zone.Graveyard,
                    TransferCategory.SbaDeathtouch,
                    events = listOf(GameEvent.CardDestroyed(cardId, seat, destruction = DestructionCause.Deathtouch)),
                ),
                Case(
                    "sacrifice",
                    Zone.Battlefield,
                    Zone.Graveyard,
                    TransferCategory.Sacrifice,
                    events =
                        listOf(
                            GameEvent.CardSacrificed(cardId, seat),
                            GameEvent.ZoneChanged(cardId, Zone.Battlefield, Zone.Graveyard),
                        ),
                ),
                Case(
                    "discard",
                    Zone.Hand,
                    Zone.Graveyard,
                    TransferCategory.Discard,
                    api = "Discard",
                    events = listOf(GameEvent.CardDiscarded(cardId, seat)),
                ),
                Case(
                    "mill",
                    Zone.Library,
                    Zone.Graveyard,
                    TransferCategory.Mill,
                    api = "Mill",
                    events = listOf(GameEvent.CardMilled(cardId, seat)),
                ),
                Case(
                    "surveil",
                    Zone.Library,
                    Zone.Graveyard,
                    TransferCategory.Surveil,
                    events = listOf(GameEvent.CardSurveiled(cardId, seat)),
                ),
                Case(
                    "exile",
                    Zone.Battlefield,
                    Zone.Exile,
                    TransferCategory.Exile,
                    events = listOf(GameEvent.CardExiled(cardId, seat)),
                ),
                Case(
                    "bounce",
                    Zone.Battlefield,
                    Zone.Hand,
                    TransferCategory.Return,
                    events = listOf(GameEvent.CardBounced(cardId, seat)),
                ),
                Case(
                    "return",
                    Zone.Graveyard,
                    Zone.Battlefield,
                    TransferCategory.Return,
                    api = "ChangeZone",
                    events = listOf(GameEvent.ZoneChanged(cardId, Zone.Graveyard, Zone.Battlefield)),
                ),
                Case(
                    "search",
                    Zone.Library,
                    Zone.Battlefield,
                    TransferCategory.Search,
                    api = "ChangeZone",
                    events = listOf(GameEvent.ZoneChanged(cardId, Zone.Library, Zone.Battlefield)),
                ),
                Case(
                    "permanent into library",
                    Zone.Battlefield,
                    Zone.Library,
                    TransferCategory.Put,
                    events = listOf(GameEvent.CardBounced(cardId, seat)),
                ),
                Case("graveyard into library", Zone.Graveyard, Zone.Library, TransferCategory.Put, api = "ChangeZone"),
                Case("dig pick", Zone.Library, Zone.Hand, TransferCategory.Put, api = "Dig"),
                Case("dig until pick", Zone.Library, Zone.Hand, TransferCategory.Put, api = "DigUntil"),
                Case(
                    "draw",
                    Zone.Library,
                    Zone.Hand,
                    TransferCategory.Draw,
                    api = "Draw",
                    events = listOf(GameEvent.ZoneChanged(cardId, Zone.Library, Zone.Hand)),
                ),
                Case(
                    "countered",
                    Zone.Stack,
                    Zone.Graveyard,
                    TransferCategory.Countered,
                    events = listOf(GameEvent.SpellResolved(cardId, true)),
                ),
                Case(
                    "put",
                    Zone.Sideboard,
                    Zone.Hand,
                    TransferCategory.Put,
                    api = "ChangeZone",
                    events = listOf(GameEvent.ZoneChanged(cardId, Zone.Sideboard, Zone.Hand)),
                ),
                Case(
                    "legend rule",
                    Zone.Battlefield,
                    Zone.Graveyard,
                    TransferCategory.SbaLegendRule,
                    events = listOf(GameEvent.LegendRuleDeath(cardId, seat)),
                ),
            )

        cases.forEach { case ->
            test("classifies ${case.name} from ordered move facts") {
                val intent = ZoneMoveLedger.fold(listOf(move(cardId, case.from, case.to, case.api)), case.events).single()
                intent.category shouldBe case.expected
                intent.origin shouldBe TransferPlanOrigin.Event
            }
        }

        cases.forEach { case ->
            test("plans ${case.name} from the authoritative event ledger") {
                val zoneMove = move(cardId, case.from, case.to, case.api)
                val previousZone = case.from.protocolZoneId()
                val destinationZone = case.to.protocolZoneId()
                val obj =
                    GameObjectInfo
                        .newBuilder()
                        .setInstanceId(100)
                        .setGrpId(12345)
                        .setZoneId(destinationZone)
                        .setOwnerSeatId(1)
                        .build()
                val zones =
                    listOf(
                        ZoneInfo
                            .newBuilder()
                            .setZoneId(destinationZone)
                            .setType(case.to.protoType())
                            .addObjectInstanceIds(100)
                            .build(),
                        ZoneInfo
                            .newBuilder()
                            .setZoneId(ZoneIds.LIMBO)
                            .setType(ZoneType.Limbo)
                            .build(),
                    )

                fun result() =
                    ZoneTransferDetector.detectZoneTransfers(
                        gameObjects = listOf(obj),
                        zones = zones,
                        events = case.events,
                        context =
                            ZoneTransferContext(
                                previousZones = mapOf(100 to previousZone),
                                keyLookup = { if (it.value == 100) cardId else null },
                                idAllocator = { InstanceIdRegistry.IdReallocation(InstanceId(100), InstanceId(200)) },
                                idLookup = { InstanceId((it as ForgeCardId).value + 1000) },
                                grpIdResolver = { GrpId(12345) },
                                zoneMoves = listOf(zoneMove),
                            ),
                    )

                val eventFirst = result()
                assertSoftly {
                    eventFirst shouldBe result()
                    eventFirst.transfers.single().category shouldBe case.expected
                    eventFirst.snapshotFallbacks.shouldBeEmpty()
                }
            }
        }

        // protocol: AnnotationOrdering.effect-order
        test("orders a token sacrifice found after the main loop before a later draw") {
            val tokenId = ForgeCardId(50)
            val drawnId = ForgeCardId(51)
            val drawn =
                GameObjectInfo
                    .newBuilder()
                    .setInstanceId(101)
                    .setGrpId(12345)
                    .setZoneId(ZoneIds.P1_HAND)
                    .setOwnerSeatId(1)
                    .build()
            val zones =
                listOf(
                    ZoneInfo
                        .newBuilder()
                        .setZoneId(ZoneIds.P1_HAND)
                        .setType(ZoneType.Hand)
                        .addObjectInstanceIds(101)
                        .build(),
                    ZoneInfo
                        .newBuilder()
                        .setZoneId(ZoneIds.BATTLEFIELD)
                        .setType(ZoneType.Battlefield)
                        .build(),
                    ZoneInfo
                        .newBuilder()
                        .setZoneId(ZoneIds.P1_GRAVEYARD)
                        .setType(ZoneType.Graveyard)
                        .build(),
                    ZoneInfo
                        .newBuilder()
                        .setZoneId(ZoneIds.LIMBO)
                        .setType(ZoneType.Limbo)
                        .build(),
                )
            val forgeIds = mapOf(100 to tokenId, 101 to drawnId)

            val transfers =
                ZoneTransferDetector
                    .detectZoneTransfers(
                        gameObjects = listOf(drawn),
                        zones = zones,
                        events = listOf(GameEvent.CardSacrificed(tokenId, seat)),
                        context =
                            ZoneTransferContext(
                                previousZones = mapOf(100 to ZoneIds.BATTLEFIELD, 101 to ZoneIds.P1_LIBRARY),
                                keyLookup = { forgeIds[it.value] },
                                idAllocator = {
                                    val old = forgeIds.entries.single { (_, id) -> id == it }.key
                                    InstanceIdRegistry.IdReallocation(InstanceId(old), InstanceId(old + 100))
                                },
                                idLookup = { InstanceId((it as ForgeCardId).value + 1000) },
                                grpIdResolver = { GrpId(12345) },
                                zoneMoves =
                                    listOf(
                                        move(tokenId, Zone.Battlefield, Zone.Graveyard, order = 0),
                                        move(drawnId, Zone.Library, Zone.Hand, order = 1),
                                    ),
                            ),
                    ).transfers

            transfers.map { it.srcZoneId } shouldContainExactly listOf(ZoneIds.BATTLEFIELD, ZoneIds.P1_LIBRARY)
        }

        test("preserves same-frame Omen cast and resolve moves") {
            val moves =
                listOf(
                    move(cardId, Zone.Hand, Zone.Stack, order = 0),
                    move(cardId, Zone.Stack, Zone.Library, order = 1),
                )
            val events = listOf(GameEvent.SpellCast(cardId, seat, isOmen = true), GameEvent.SpellResolved(cardId, false))

            ZoneMoveLedger.fold(moves, events).map { it.category } shouldContainExactly
                listOf(TransferCategory.CastSpell, TransferCategory.Resolve)
        }

        test("preserves same-frame Paradigm cast and exile moves") {
            val ownEffect = ZoneMoveCause(cardId, 159, 158, "ChangeZone", false)
            val moves =
                listOf(
                    move(cardId, Zone.Hand, Zone.Stack, order = 0),
                    ZoneMove(1, cardId, Zone.Stack, Zone.Exile, ownEffect),
                )
            val events =
                listOf(
                    GameEvent.SpellCast(cardId, seat),
                    GameEvent.SpellResolved(cardId, false, rootAbilityForgeId = 158),
                )

            ZoneMoveLedger.fold(moves, events).map { it.category } shouldContainExactly
                listOf(TransferCategory.CastSpell, TransferCategory.Exile)
        }

        test("classifies a resolved spell a replacement exiles as its resolution") {
            val replacement = ZoneMoveCause(cardId, 48, 48, "ChangeZone", false)
            val moves = listOf(ZoneMove(0, cardId, Zone.Stack, Zone.Exile, replacement))
            val resolved = GameEvent.SpellResolved(cardId, false, rootAbilityForgeId = 44)
            val fizzled = GameEvent.SpellResolved(cardId, true, rootAbilityForgeId = 44)

            assertSoftly {
                ZoneMoveLedger.fold(moves, listOf(resolved)).single().category shouldBe TransferCategory.Resolve
                ZoneMoveLedger.fold(moves, listOf(fizzled)).single().category shouldBe TransferCategory.Countered
                ZoneMoveLedger.fold(moves, emptyList()).single().category shouldBe TransferCategory.Exile
                ZoneMoveLedger.fold(moves, listOf(GameEvent.SpellResolved(cardId, false))).single().category shouldBe
                    TransferCategory.Exile
                ZoneMoveLedger
                    .fold(listOf(ZoneMove(0, cardId, Zone.Stack, Zone.Exile, null)), listOf(resolved))
                    .single()
                    .category shouldBe TransferCategory.Exile
            }
        }

        test("matches Warp exile to its frozen cause identity") {
            val unrelatedCardId = ForgeCardId(43)
            val warpCause = ZoneMoveCause(cardId, 327, 327, "ChangeZone", false)
            val unrelatedCause = ZoneMoveCause(unrelatedCardId, 501, 501, "ChangeZone", false)
            val moves =
                listOf(
                    ZoneMove(0, cardId, Zone.Battlefield, Zone.Exile, warpCause),
                    ZoneMove(1, unrelatedCardId, Zone.Battlefield, Zone.Exile, unrelatedCause),
                )
            val events =
                listOf(
                    GameEvent.SpellResolved(
                        cardId = cardId,
                        hasFizzled = false,
                        isTrigger = true,
                        abilityForgeId = 328,
                        abilityGrpId = 372,
                        rootAbilityForgeId = 328,
                        stackAbilityForgeId = 327,
                    ),
                )

            ZoneMoveLedger.fold(moves, events).map { it.category } shouldContainExactly
                listOf(TransferCategory.Warp, TransferCategory.Exile)
        }

        test("does not bleed a destroy event into a later move of the same card") {
            val moves =
                listOf(
                    move(cardId, Zone.Battlefield, Zone.Graveyard, order = 0),
                    move(cardId, Zone.Graveyard, Zone.Battlefield, order = 1),
                )

            val intents = ZoneMoveLedger.fold(moves, listOf(GameEvent.CardDestroyed(cardId, seat)))

            intents.map { it.category } shouldContainExactly
                listOf(TransferCategory.Destroy, TransferCategory.Return)
            intents.map { it.origin } shouldContainExactly
                listOf(TransferPlanOrigin.Event, TransferPlanOrigin.SnapshotFallback)
        }

        test("uses frozen cause identity as the transfer source") {
            val sourceId = ForgeCardId(7)
            val intent =
                ZoneMoveLedger
                    .fold(
                        listOf(
                            ZoneMove(
                                order = 0,
                                cardId = cardId,
                                from = Zone.Library,
                                to = Zone.Graveyard,
                                cause = ZoneMoveCause(sourceId, 91, 90, "Mill", false, stackAbilityForgeId = 92),
                            ),
                        ),
                        emptyList(),
                    ).single()

            assertSoftly {
                intent.sourceCardId shouldBe sourceId
                intent.sourceAbilityForgeId shouldBe 91
                intent.rootAbilityForgeId shouldBe 90
                intent.stackAbilityForgeId shouldBe 92
            }
        }
    })

private fun move(
    cardId: ForgeCardId,
    from: Zone,
    to: Zone,
    api: String? = null,
    order: Int = 0,
): ZoneMove =
    ZoneMove(
        order = order,
        cardId = cardId,
        from = from,
        to = to,
        cause = api?.let { ZoneMoveCause(ForgeCardId(7), 91, 90, it, false) },
    )

private fun Zone.protocolZoneId(): Int =
    when (this) {
        Zone.Hand -> ZoneIds.P1_HAND
        Zone.Library -> ZoneIds.P1_LIBRARY
        Zone.Graveyard -> ZoneIds.P1_GRAVEYARD
        Zone.Battlefield -> ZoneIds.BATTLEFIELD
        Zone.Exile -> ZoneIds.EXILE
        Zone.Stack -> ZoneIds.STACK
        Zone.Command -> ZoneIds.COMMAND
        Zone.Sideboard -> ZoneIds.P1_SIDEBOARD
        Zone.Other -> ZoneIds.SUPPRESSED
    }

private fun Zone.protoType(): ZoneType =
    when (this) {
        Zone.Hand -> ZoneType.Hand
        Zone.Library -> ZoneType.Library
        Zone.Graveyard -> ZoneType.Graveyard
        Zone.Battlefield -> ZoneType.Battlefield
        Zone.Exile -> ZoneType.Exile
        Zone.Stack -> ZoneType.Stack
        Zone.Command -> ZoneType.Command
        Zone.Sideboard -> ZoneType.Sideboard
        Zone.Other -> ZoneType.Suppressed
    }

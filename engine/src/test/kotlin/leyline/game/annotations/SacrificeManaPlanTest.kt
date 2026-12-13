package leyline.game.annotations

import forge.card.MagicColor
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.game.codes.DetailKeys
import leyline.game.event.GameEvent
import leyline.game.mapping.ZoneIds
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class SacrificeManaPlanTest :
    FunSpec({
        tags(UnitTag)

        test("sacrifice claims name each spent unit of the matching cast and leave other spends intact") {
            val treasureA = ForgeCardId(1)
            val treasureB = ForgeCardId(2)
            val land = ForgeCardId(3)
            val spell = ForgeCardId(10)
            val consumer = GameEvent.ManaPaymentConsumer(spell, rootAbilityForgeId = 451)
            val seat = SeatId(1)
            val previousCast =
                GameEvent.SpellCast(
                    spell,
                    seat,
                    rootAbilityForgeId = 450,
                    manaPayments = listOf(GameEvent.ManaPayment(treasureA, MagicColor.RED.toInt(), fromPool = true)),
                )
            val currentCast =
                GameEvent.SpellCast(
                    spell,
                    seat,
                    rootAbilityForgeId = 451,
                    manaPayments =
                        listOf(
                            GameEvent.ManaPayment(land, MagicColor.GREEN.toInt()),
                            GameEvent.ManaPayment(treasureA, MagicColor.RED.toInt(), tapsSource = false),
                            GameEvent.ManaPayment(treasureB, MagicColor.GREEN.toInt()),
                            GameEvent.ManaPayment(treasureA, MagicColor.BLACK.toInt(), tapsSource = false),
                        ),
                )
            val events =
                listOf(
                    GameEvent.CardSacrificed(treasureA, seat, sourceCardId = treasureA, costPayment = true),
                    GameEvent.ManaAbilityActivated(treasureA, seat, "R B", paymentConsumer = consumer),
                    previousCast,
                    GameEvent.CardSacrificed(treasureB, seat, sourceCardId = treasureB, costPayment = true),
                    GameEvent.ManaAbilityActivated(treasureB, seat, "G", paymentConsumer = consumer),
                    currentCast,
                )
            val plan = SacrificeManaPlan.from(listOf(sacrifice(treasureA), sacrifice(treasureB)), events)
            val ordinaryMana =
                MechanicAnnotations
                    .mechanicAnnotations(
                        events,
                        idResolver = { InstanceId(it.value + 100) },
                        effectIdAllocator = { error("No effects are expected") },
                        sacrificePaymentUnitsByCastEvent = plan.claimedUnitsByCastEvent,
                    ).transient
                    .filter { AnnotationType.ManaPaid in it.typeList }
            assertSoftly {
                plan.byOriginalInstanceId shouldBe mapOf(101 to SacrificeManaClaim(5, setOf(1, 3)), 102 to SacrificeManaClaim(5, setOf(2)))
                ordinaryMana.map { it.affectorId to it.detailInt(DetailKeys.COLOR) } shouldBe
                    listOf(101 to ManaColor.Red_afc9.number, 103 to ManaColor.Green_afc9.number)
            }
        }

        test("a non-source sacrifice and an earlier floated unit never supply a sacrifice payment bracket") {
            val source = ForgeCardId(1)
            val other = ForgeCardId(2)
            val spell = ForgeCardId(10)
            val seat = SeatId(1)
            val consumer = GameEvent.ManaPaymentConsumer(spell, rootAbilityForgeId = 401)
            for ((cause, fromPool) in listOf(source to true, other to false)) {
                val cast =
                    GameEvent.SpellCast(
                        spell,
                        seat,
                        manaPayments = listOf(GameEvent.ManaPayment(source, MagicColor.RED.toInt(), fromPool = fromPool)),
                        rootAbilityForgeId = 401,
                    )
                val events =
                    listOf(
                        GameEvent.CardSacrificed(source, seat, sourceCardId = cause, costPayment = true),
                        GameEvent.ManaAbilityActivated(source, seat, "R", paymentConsumer = consumer),
                        cast,
                    )
                SacrificeManaPlan.from(listOf(sacrifice(source)), events).byOriginalInstanceId.shouldBeEmpty()
            }
        }
    })

private fun sacrifice(source: ForgeCardId): AppliedTransfer =
    AppliedTransfer(
        origId = source.value + 100,
        newId = source.value + 200,
        category = TransferCategory.Sacrifice,
        srcZoneId = ZoneIds.BATTLEFIELD,
        destZoneId = ZoneIds.P1_GRAVEYARD,
        forgeCardId = source,
        grpId = 1,
        ownerSeatId = 1,
    )

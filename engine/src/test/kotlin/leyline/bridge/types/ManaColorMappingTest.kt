package leyline.bridge.types

import forge.card.ColorSet
import forge.card.mana.ManaCost
import forge.card.mana.ManaCostShard
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class ManaColorMappingTest :
    FunSpec({
        tags(UnitTag)

        test("maps Forge snow mana shard") {
            assertSoftly {
                ManaColorMapping.fromShard(ManaCostShard.S) shouldBe ManaColor.Snow_afc9
                ManaColorMapping.deriveManaCost(ManaCost("S S")) shouldBe listOf(ManaColor.Snow_afc9 to 2)
            }
        }

        test("maps Forge payment shards to client payment colors") {
            assertSoftly {
                ManaColorMapping.paymentWireColor(ManaCostShard.WHITE) shouldBe ManaColor.White_afc9
                ManaColorMapping.paymentWireColor(ManaCostShard.GENERIC) shouldBe ManaColor.Colorless_afc9
                ManaColorMapping.paymentWireColor(ManaCostShard.BG, ColorSet.fromNames("B")) shouldBe ManaColor.Black_afc9
                ManaColorMapping.paymentWireColor(ManaCostShard.BG, ColorSet.fromNames("G")) shouldBe ManaColor.Green_afc9
            }
        }

        test("counts a window's cost symbols, generic first, hybrid kept") {
            val counts = ManaColorMapping.paymentShardCounts(ManaCost("5 B/G B/G"))
            assertSoftly {
                counts shouldBe listOf(ManaCostShard.GENERIC to 5, ManaCostShard.BG to 2)
                ManaColorMapping.manaCostOf(counts).shortString shouldBe ManaCost("5 B/G B/G").shortString
                ManaColorMapping.requirementColors(ManaCostShard.BG) shouldBe listOf(ManaColor.Black_afc9, ManaColor.Green_afc9)
            }
        }

        test("derives action cost pairs with generic last") {
            ManaColorMapping.deriveManaCostWithGenericLast(ManaCost("2 W U")) shouldBe
                listOf(ManaColor.White_afc9 to 1, ManaColor.Blue_afc9 to 1, ManaColor.Generic to 2)
        }
    })

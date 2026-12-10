package leyline.bridge.types

import forge.card.mana.ManaCostShard
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag

class ManaCostTextTest :
    FunSpec({
        tags(UnitTag)

        test("formats generic, WUBRG and hybrid symbols") {
            ManaCostText.clientText(
                listOf(
                    ManaCostShard.GENERIC to 2,
                    ManaCostShard.WHITE to 1,
                    ManaCostShard.BLUE to 2,
                    ManaCostShard.BG to 2,
                ),
            ) shouldBe "o2oWoUoUo(B/G)o(B/G)"
        }
    })

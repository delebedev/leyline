package leyline.game.mapping

import forge.card.mana.ManaCost
import forge.card.mana.ManaCostParser
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.game.mapping.ActionAutoTapSupport.ManaSource
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import kotlin.time.Duration.Companion.seconds

class ActionAutoTapSupportTest :
    FunSpec({

        tags(UnitTag)

        fun cost(text: String) = ManaCost(ManaCostParser(text))

        fun lands(
            color: ManaColor,
            count: Int,
            firstId: Int = 1,
        ) = (firstId until firstId + count).map { ManaSource(it, color, abilityGrpId = 1000 + it, fromSnow = false) }

        /** One card per id, each with an entry for every colour, like a five-colour land. */
        fun anyColorLands(
            count: Int,
            firstId: Int = 1,
        ) = (firstId until firstId + count).flatMap { id ->
            listOf(ManaColor.White_afc9, ManaColor.Blue_afc9, ManaColor.Black_afc9, ManaColor.Red_afc9, ManaColor.Green_afc9)
                .map { ManaSource(id, it, abilityGrpId = 1000 + id, fromSnow = false) }
        }

        test("a large hybrid cost is planned over distinct cards").config(timeout = 2.seconds) {
            val plan = ActionAutoTapSupport.planHybridPayment(cost("9 B/G B/G"), anyColorLands(12)).shouldNotBeNull()

            plan shouldHaveSize 11
            plan.map { it.first.instanceId }.toSet() shouldHaveSize 11
        }

        test("too few source cards for the symbols gives no plan at once").config(timeout = 2.seconds) {
            ActionAutoTapSupport.planHybridPayment(cost("9 B/G B/G"), anyColorLands(10)).shouldBeNull()
        }

        test("an unpayable colour mix over many sources fails fast").config(timeout = 2.seconds) {
            val sources = anyColorLands(9) + lands(ManaColor.Colorless_afc9, 3, firstId = 20)

            ActionAutoTapSupport.planHybridPayment(cost("B/G B/G B/G B/G B/G B/G B/G B/G B/G B/G 2"), sources).shouldBeNull()
        }

        test("an X still in the cost needs no source") {
            val plan = ActionAutoTapSupport.planHybridPayment(cost("X G/U G/U"), lands(ManaColor.Blue_afc9, 2)).shouldNotBeNull()

            plan.map { it.second } shouldBe listOf(ManaColor.Blue_afc9, ManaColor.Blue_afc9)
        }
    })

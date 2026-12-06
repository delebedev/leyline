package leyline.game.mapping

import forge.card.mana.ManaCost
import forge.card.mana.ManaCostParser
import io.kotest.assertions.assertSoftly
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
            val plan = ActionAutoTapSupport.planPayment(cost("9 B/G B/G"), anyColorLands(12)).shouldNotBeNull()

            plan shouldHaveSize 11
            plan.map { it.instanceId }.toSet() shouldHaveSize 11
        }

        test("too few source cards for the symbols gives no plan at once").config(timeout = 2.seconds) {
            ActionAutoTapSupport.planPayment(cost("9 B/G B/G"), anyColorLands(10)).shouldBeNull()
        }

        test("an unpayable colour mix over many sources fails fast").config(timeout = 2.seconds) {
            val sources = anyColorLands(9) + lands(ManaColor.Colorless_afc9, 3, firstId = 20)

            ActionAutoTapSupport.planPayment(cost("B/G B/G B/G B/G B/G B/G B/G B/G B/G B/G 2"), sources).shouldBeNull()
        }

        test("one activation that makes three mana of its colour pays a colour and two generic") {
            val lotus = anyColorLands(1).map { it.copy(amount = 3) }

            val plan = ActionAutoTapSupport.planPayment(cost("2 R"), lotus).shouldNotBeNull()

            plan.map { it.color to it.amount } shouldBe listOf(ManaColor.Red_afc9 to 3)
            ActionAutoTapSupport.planPayment(cost("R G"), lotus).shouldBeNull()
        }

        test("coloured and hybrid symbols are paid from mana left on an activation already chosen") {
            val lotus = anyColorLands(1).map { it.copy(amount = 3) }
            val wastesThenLotus = lands(ManaColor.Colorless_afc9, 1) + anyColorLands(1, firstId = 5).map { it.copy(amount = 3) }

            assertSoftly {
                ActionAutoTapSupport.planPayment(cost("R R"), lotus).shouldNotBeNull().map { it.color to it.amount } shouldBe
                    listOf(ManaColor.Red_afc9 to 3)
                ActionAutoTapSupport.planPayment(cost("R R R R"), lotus).shouldBeNull()
                ActionAutoTapSupport.planPayment(cost("B/G B/G"), wastesThenLotus).shouldNotBeNull().map { it.instanceId } shouldBe
                    listOf(5)
            }
        }

        test("leftover mana is spent before another card is tapped") {
            val sources = lands(ManaColor.Colorless_afc9, 1).map { it.copy(amount = 2) } + lands(ManaColor.Colorless_afc9, 2, firstId = 5)

            ActionAutoTapSupport.planPayment(cost("2"), sources).shouldNotBeNull().map { it.instanceId } shouldBe listOf(1)
        }

        test("a Phyrexian symbol takes a source of its colour only when the rest of the cost leaves one") {
            assertSoftly {
                ActionAutoTapSupport.planPayment(cost("1 R/P"), lands(ManaColor.Red_afc9, 2)).shouldNotBeNull() shouldHaveSize 2
                ActionAutoTapSupport.planPayment(cost("1 R/P"), lands(ManaColor.Red_afc9, 1)).shouldNotBeNull() shouldHaveSize 1
                ActionAutoTapSupport.planPayment(cost("G/W/P"), lands(ManaColor.White_afc9, 1)).shouldNotBeNull() shouldHaveSize 1
                ActionAutoTapSupport.planPayment(cost("G/W/P"), lands(ManaColor.Blue_afc9, 1)).shouldNotBeNull() shouldHaveSize 0
            }
        }

        test("an X still in the cost needs no source") {
            val plan = ActionAutoTapSupport.planPayment(cost("X G/U G/U"), lands(ManaColor.Blue_afc9, 2)).shouldNotBeNull()

            plan.map { it.color } shouldBe listOf(ManaColor.Blue_afc9, ManaColor.Blue_afc9)
        }
    })

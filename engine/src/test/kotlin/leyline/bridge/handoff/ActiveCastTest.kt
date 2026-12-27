package leyline.bridge.handoff

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag

class ActiveCastTest :
    FunSpec({
        tags(UnitTag)

        test("the same cast can read its pay and decline answers repeatedly") {
            val active = ActiveCast()
            val choices = CastChoices(keywordCostAnswers = mapOf("Casualty" to false, "Offspring" to true))
            active.during(choices) {
                repeat(2) {
                    assertSoftly {
                        active.keywordCostAnswer("Casualty") shouldBe false
                        active.keywordCostAnswer("Offspring") shouldBe true
                        active.keywordCostAnswer("Conspire") shouldBe null
                    }
                }
            }
            active.keywordCostAnswer("Casualty") shouldBe null
        }

        test("a nested cast has only its own answers and restores the enclosing cast after cancellation") {
            val active = ActiveCast()
            val outer = CastChoices(flashbackGrpId = 10, keywordCostAnswers = mapOf("Casualty" to true))
            active.during(outer) {
                active.during(CastChoices()) {
                    assertSoftly {
                        active.keywordCostAnswer("Casualty") shouldBe null
                        active.flashbackGrpId shouldBe null
                        active.take() shouldBe CastChoices()
                    }
                }
                val inner = CastChoices(keywordCostAnswers = mapOf("Casualty" to false))
                assertSoftly {
                    shouldThrow<ModalCastCancelledException> {
                        active.during(inner) {
                            active.keywordCostAnswer("Casualty") shouldBe false
                            throw ModalCastCancelledException()
                        }
                    }
                    active.keywordCostAnswer("Casualty") shouldBe true
                    active.flashbackGrpId shouldBe 10
                    active.take() shouldBe outer
                    active.take() shouldBe null
                }
            }
            active.keywordCostAnswer("Casualty") shouldBe null
        }
    })

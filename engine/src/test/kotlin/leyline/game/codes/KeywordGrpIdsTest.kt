package leyline.game.codes

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.game.codes.KeywordGrpIds

class KeywordGrpIdsTest :
    FunSpec({
        tags(UnitTag)
        test("trample resolves to 14") { KeywordGrpIds.forKeyword("Trample") shouldBe 14 }
        test("flying resolves to 8") { KeywordGrpIds.forKeyword("Flying") shouldBe 8 }
        test("defender resolves to its shared row 2") { KeywordGrpIds.forKeyword("Defender") shouldBe 2 }
        test("unknown keyword returns null") { KeywordGrpIds.forKeyword("Flanking").shouldBeNull() }
        test("a keyword known only on printed rows does not resolve a grant") {
            for (keyword in listOf("Flash", "Intimidate", "Shroud", "Prowess", "Ward", "Toxic", "Annihilator")) {
                withClue(keyword) { KeywordGrpIds.forKeyword(keyword).shouldBeNull() }
            }
        }
    })

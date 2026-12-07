package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.beOnBattlefieldOf
import leyline.testkit.promptOptionGaps
import wotc.mtgo.gre.external.messaging.Messages.IdType
import wotc.mtgo.gre.external.messaging.Messages.SelectionContext
import wotc.mtgo.gre.external.messaging.Messages.SelectionListType

/** A spellbook draft offers cards outside the game by their card definitions (`SelectNReq.md`, Definitions). */
class SpellbookDraftChoiceTest :
    SessionTest({
        session(
            "Adaptive Armorer's draft offers the spellbook cards and puts the chosen one onto the battlefield",
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Plains;Plains;Plains;Plains
            humanhand=Adaptive Armorer
            humanlibrary=Plains;Plains;Plains;Plains;Plains
            ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
            """.trimIndent(),
        ) {
            val req = castSpellUntilSelectNReq("Adaptive Armorer")
            val offered = req.idsList.map { bridge.cardRepository.findNameByGrpId(it) }
            assertSoftly {
                req.context shouldBe SelectionContext.Resolution_a163
                req.listType shouldBe SelectionListType.Dynamic
                req.idType shouldBe IdType.CardGrpId
                req.minSel shouldBe 1
                req.maxSel shouldBe 1
                offered.filterNotNull() shouldHaveSize 3
                bridge.promptOptionGaps().shouldBeEmpty()
            }
            respondToSelectN(listOf(req.idsList.last()))
            passUntilResolved()
            checkNotNull(offered.last()) should beOnBattlefieldOf(human)
        }
    })

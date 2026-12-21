package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.interaction.SpellAbilityShapes
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.SelectionContext

/** Cultivate's family splits its revealed lands: one onto the battlefield, the other into hand. */
class LibrarySplitPromptTest :
    SessionTest({
        fun puzzle(
            hand: String,
            battlefield: String,
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$hand
            humanbattlefield=$battlefield
            humanlibrary=Plains;Island;Grizzly Bears
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        // protocol: SelectNReq.library-split
        fun GREToClientMessage.shouldBeLibrarySplit() {
            val req = selectNReq
            val sourceId = req.sourceId
            assertSoftly {
                prompt.promptId shouldBe 1965
                prompt.parametersList.map { it.parameterName to it.numberValue } shouldBe listOf("CardId" to sourceId)
                req.prompt.parametersList.shouldBeEmpty()
                req.unfilteredIdsList.shouldBeEmpty()
                req.idsCount shouldBe 2
                req.minSel shouldBe 1
                req.maxSel shouldBe 1
                req.context shouldBe SelectionContext.Resolution_a163
                sourceId shouldNotBe 0
                allowCancel shouldBe AllowCancel.No_a526
            }
        }

        for ((spell, lands) in listOf("Cultivate" to "Forest;Forest;Forest", "Kodama's Reach" to "Forest;Forest;Forest")) {
            session(
                "$spell asks which revealed land goes onto the battlefield",
                puzzle = puzzle(spell, lands),
                fullControl = true,
            ) {
                castSpellUntilSearchReq(spell).let { search -> respondToSearch(search.itemsSoughtList.take(2)) }
                val split = checkNotNull(pendingPrompt()?.takeIf { it.hasSelectNReq() }) { "Expected the split choice" }
                split.shouldBeLibrarySplit()
                respondToSelectN(split.selectNReq.idsList.take(1))
                passUntilResolved()
                assertSoftly {
                    human.getZone(ZoneType.Battlefield).cards.count { it.name == "Plains" || it.name == "Island" } shouldBe 1
                    human.getZone(ZoneType.Hand).cards.count { it.name == "Plains" || it.name == "Island" } shouldBe 1
                }
            }
        }

        session(
            "Troop of Ponies asks which revealed land goes onto the battlefield",
            puzzle = puzzle("Grizzly Bears", "Troop of Ponies;Forest;Forest"),
            fullControl = true,
        ) {
            activateAbility("Troop of Ponies").shouldBe(true)
            passUntil(maxPasses = 4) { pendingPrompt()?.hasSearchReq() == true } shouldBe true
            respondToSearch(pendingPrompt()!!.searchReq.itemsSoughtList.take(2))
            val split = checkNotNull(pendingPrompt()?.takeIf { it.hasSelectNReq() }) { "Expected the split choice" }
            split.shouldBeLibrarySplit()
        }

        session(
            "an opponent's split of the revealed lands stays an ordinary library choice",
            puzzle = puzzle("Cultivate;Elemental Teachings", "Forest"),
            fullControl = true,
        ) {
            fun firstStep(name: String) =
                human.hand
                    .card(name)
                    .spellAbilities
                    .single()
                    .subAbility
            assertSoftly {
                SpellAbilityShapes.isLibrarySplitToHand(firstStep("Cultivate")) shouldBe true
                SpellAbilityShapes.isLibrarySplitToHand(firstStep("Elemental Teachings")) shouldBe false
            }
        }
    })

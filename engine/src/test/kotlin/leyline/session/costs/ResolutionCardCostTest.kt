package leyline.session.costs

import forge.card.MagicColor
import forge.game.keyword.Keyword
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.beOnBattlefieldOf

class ResolutionCardCostTest :
    SessionTest({
        val puzzle =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Forest;Forest
            humanhand=Grizzly Bears;Forest
            humanlibrary=Forest;Forest;Forest;Forest;Forest
            aibattlefield=Charismatic Conqueror
            ailibrary=Plains;Plains;Plains;Plains;Plains
            """.trimIndent()

        for (accept in listOf(false, true)) {
            session(
                if (accept) "paying the entrant tap cost prevents the Vampire" else "declining the entrant tap cost creates the Vampire",
                puzzle = puzzle,
                fullControl = true,
            ) {
                castSpellByName("Grizzly Bears").shouldBeTrue()
                passUntil(maxPasses = 8) { allMessages.any { it.hasSelectTargetsReq() } }.shouldBeTrue()
                val entrant = human.battlefield.card("Grizzly Bears")
                if (accept) {
                    selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
                } else {
                    cancelAction()
                }
                passUntilResolved()

                val tokens = ai.getZone(ZoneType.Battlefield).cards.filter { it.isToken }
                assertSoftly {
                    entrant.isTapped shouldBe accept
                    tokens shouldHaveSize if (accept) 0 else 1
                    if (!accept) {
                        val token = tokens.single()
                        token.controller shouldBe ai
                        token.type.hasSubtype("Vampire").shouldBeTrue()
                        token.color.color shouldBe MagicColor.WHITE
                        token.netPower shouldBe 1
                        token.netToughness shouldBe 1
                        token.hasKeyword(Keyword.LIFELINK).shouldBeTrue()
                    }
                }
                val continued = playLand("Forest")
                assertSoftly {
                    continued.shouldBeTrue()
                    human.getZone(ZoneType.Battlefield).cards.count { it.name == "Forest" } shouldBe 3
                    game().isGameOver shouldBe false
                }
            }
        }

        val castTrigger =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Wastes;Wastes;Wastes;Wastes;Wastes;Wastes;Wastes;Wastes;Wastes
            humanhand=Herigast, Erupting Nullkite;Grizzly Bears;Mountain
            humanlibrary=Forest;Forest;Forest;Forest;Forest
            ailibrary=Plains;Plains;Plains;Plains;Plains
            """.trimIndent()

        for (accept in listOf(false, true)) {
            session(
                if (accept) "exiling the whole hand for a cast trigger draws the cards" else "declining to exile the hand keeps it",
                puzzle = castTrigger,
                fullControl = true,
            ) {
                holdNextOptionalAction()
                castSpellByName("Herigast, Erupting Nullkite").shouldBeTrue()
                passUntil(maxPasses = 8) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
                respondToOptionalAction(accept)
                passUntilResolved()

                assertSoftly {
                    human.getZone(ZoneType.Exile).cards.map { it.name } shouldContainExactlyInAnyOrder
                        if (accept) listOf("Grizzly Bears", "Mountain") else emptyList()
                    human.getZone(ZoneType.Hand).cards.map { it.name } shouldContainExactlyInAnyOrder
                        if (accept) listOf("Forest", "Forest", "Forest") else listOf("Grizzly Bears", "Mountain")
                    allMessages.count { it.hasOptionalActionMessage() } shouldBe 1
                    "Herigast, Erupting Nullkite" should beOnBattlefieldOf(human)
                }
                playLand(if (accept) "Forest" else "Mountain").shouldBeTrue()
            }
        }
    })

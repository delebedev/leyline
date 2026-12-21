package leyline.behavior.mechanics.saga

import forge.game.zone.ZoneType
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.allGameObjects
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

/** On the Forge card catalog, a chapter ability on the stack reads as its printed chapter, never as the `Chapter` script line. */
class SagaChapterTextTest :
    SessionTest({
        fun MatchFlowHarness.chapterTexts(saga: String): List<String> {
            val sagaIid =
                bridge.instanceId(
                    human
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .single { it.name == saga },
                )
            return allMessages
                .allGameObjects()
                .filter { it.type == GameObjectType.Ability && it.parentId == sagaIid }
                .distinctBy { it.instanceId }
                .map {
                    bridge.cardRepository
                        .findAbilityLocalization(it.grpId)
                        ?.text
                        .orEmpty()
                }
        }

        session("each chapter reads as its own printed chapter", puzzleFile = "data/puzzles/saga-history-cast.pzl", fullControl = true) {
            check(castSpellByName("History of Benalia")) { "Could not cast History of Benalia" }
            advanceToPhase("MAIN1", turn = 5)
            chapterTexts("History of Benalia") shouldBe
                listOf(
                    "I, II — Create a 2/2 white Knight creature token with vigilance.",
                    "I, II — Create a 2/2 white Knight creature token with vigilance.",
                    "III — Knights you control get +2/+1 until end of turn.",
                )
        }

        session(
            "a random-mode chapter reads as its chapter with every mode",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Summon: Magus Sisters
                humanbattlefield=Forest;Forest;Forest;Forest;Forest;Grizzly Bears
                humanlibrary=Forest;Forest;Forest;Forest;Forest
                aibattlefield=Grizzly Bears
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            check(castSpellByName("Summon: Magus Sisters")) { "Could not cast Summon: Magus Sisters" }
            check(
                passUntil(maxPasses = 10) { allMessages.allGameObjects().any { it.type == GameObjectType.Ability } },
            ) { "No chapter I on the stack" }
            chapterTexts("Summon: Magus Sisters").first() shouldBe
                """
                I, II, III — Choose one at random —
                • Combine Powers! — Put three +1/+1 counters on target creature.
                • Defense! — Put a shield counter on target creature. You gain 3 life.
                • Fight! — This creature fights up to one target creature an opponent controls.
                """.trimIndent()
        }
    })

package leyline.session.selection

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.bridge.ActionManaCosts
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import wotc.mtgo.gre.external.messaging.Messages.ZoneType
import forge.game.zone.ZoneType as ForgeZoneType

/** "Look at an opponent's hand, then choose any card name": the hand stays in view while the name is asked. */
class NamePromptHandLookTest :
    SessionTest({
        fun puzzle(card: String) =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$card
            humanbattlefield=Plains;Plains;Plains
            humanlibrary=Plains;Plains
            aihand=Grizzly Bears;Shock
            aibattlefield=Mountain;Mountain
            ailibrary=Forest;Forest
            """.trimIndent()

        for (card in listOf("Anointed Peacekeeper", "Sorcerous Spyglass")) {
            session("$card shows the looked-at hand until a name is accepted", puzzle = puzzle(card), fullControl = true) {
                castSpellByName(card).shouldBeTrue()
                passUntil(maxPasses = 4) { pendingPrompt()?.hasStringInputReq() == true }.shouldBeTrue()
                val prompt = checkNotNull(pendingPrompt())
                assertSoftly {
                    lookedAt() shouldContainExactlyInAnyOrder listOf("Grizzly Bears", "Shock")
                    looks().map { it.visibility to it.viewersList }.distinct() shouldBe listOf(Visibility.Private to listOf(1))
                    prompt.gameStateId shouldBe allMessages.last { it.hasGameStateMessage() }.gameStateId
                }

                respondToCardName("no such card")
                assertSoftly {
                    pendingPrompt()?.msgId shouldBe allMessages.last { it.hasStringInputReq() }.msgId
                    lookedAt() shouldContainExactlyInAnyOrder listOf("Grizzly Bears", "Shock")
                }

                // The name may be one the hand does not hold.
                respondToCardName("Lightning Bolt")
                passUntilResolved()
                assertSoftly {
                    human.battlefield.card(card).namedCards shouldBe listOf("Lightning Bolt")
                    lookedAt() shouldBe emptyList()
                }
            }
        }

        session(
            "a hand looked at when Anointed Peacekeeper returns through another spell stays private",
            puzzle =
                puzzle("Cloudshift").replace(
                    "humanbattlefield=",
                    "humanbattlefield=Anointed Peacekeeper|NamedCard:Lightning Bolt;",
                ),
            fullControl = true,
        ) {
            castSpellByName("Cloudshift").shouldBeTrue()
            if (pendingPrompt()?.hasSelectTargetsReq() == true) {
                selectTargets(listOf(human.battlefield.iid("Anointed Peacekeeper")))
            }
            passUntil(maxPasses = 4) { pendingPrompt()?.hasStringInputReq() == true }.shouldBeTrue()
            assertSoftly {
                lookedAt() shouldContainExactlyInAnyOrder listOf("Grizzly Bears", "Shock")
                looks().map { it.visibility to it.viewersList }.distinct() shouldBe listOf(Visibility.Private to listOf(1))
            }
        }

        session(
            "a token copy of Anointed Peacekeeper shows the hand with its own name request",
            puzzle =
                puzzle("Cackling Counterpart").replace(
                    "humanbattlefield=",
                    "humanbattlefield=Anointed Peacekeeper|NamedCard:Lightning Bolt;Island;Island;Island;",
                ),
            fullControl = true,
        ) {
            castSpellByName("Cackling Counterpart").shouldBeTrue()
            selectTargets(listOf(human.battlefield.iid("Anointed Peacekeeper")))
            passUntil(maxPasses = 4) { pendingPrompt()?.hasStringInputReq() == true }.shouldBeTrue()
            val source = checkNotNull(pendingPrompt()).stringInputReq.sourceId
            lookedAt() shouldContainExactlyInAnyOrder listOf("Grizzly Bears", "Shock")
            respondToCardName("Shock")
            passUntilResolved()
            val token = human.getZone(ForgeZoneType.Battlefield).cards.single { it.isToken }
            assertSoftly {
                token.namedCards shouldBe listOf("Shock")
                human.battlefield.iid(token) shouldBe source
                lookedAt() shouldBe emptyList()
            }
        }

        session(
            "a second card named in the same resolution does not show the hand the first one looked at",
            puzzle =
                puzzle("Open the Vaults").replace(
                    "humanbattlefield=",
                    "humangraveyard=Sorcerous Spyglass;Pithing Needle\n            humanbattlefield=Plains;Plains;Plains;",
                ),
            fullControl = true,
        ) {
            castSpellByName("Open the Vaults").shouldBeTrue()
            passUntil(maxPasses = 4) { pendingPrompt()?.hasStringInputReq() == true }.shouldBeTrue()
            val shown =
                List(2) {
                    val prompt = checkNotNull(pendingPrompt())
                    val source = checkNotNull(cardByIid(prompt.stringInputReq.sourceId)).name
                    val cards = lookedAt().size
                    respondToCardName("Lightning Bolt")
                    source to cards
                }
            shown.toMap() shouldBe mapOf("Sorcerous Spyglass" to 2, "Pithing Needle" to 0)
        }

        session(
            "the name chosen for Anointed Peacekeeper costs its opponent {2} more",
            puzzle = puzzle("Anointed Peacekeeper"),
            fullControl = true,
        ) {
            castSpellByName("Anointed Peacekeeper").shouldBeTrue()
            passUntil(maxPasses = 4) { pendingPrompt()?.hasStringInputReq() == true }.shouldBeTrue()
            respondToCardName("Shock")
            passUntilResolved()
            val shock = ai.getZone(ForgeZoneType.Hand).cards.single { it.name == "Shock" }
            ActionManaCosts.computeEffectiveCost(shock.firstSpellAbility, ai).toString() shouldBe "{2}{R}"
        }
    })

/** The cards the player is shown now: a view that ended leaves the revealed zone. */
private fun MatchFlowHarness.looks() =
    accumulator.zones.values
        .filter { it.type == ZoneType.Revealed }
        .flatMap { it.objectInstanceIdsList }
        .map(accumulator.objects::getValue)

private fun MatchFlowHarness.lookedAt() = looks().map { checkNotNull(TestCardRegistry.repo.findNameByGrpId(it.grpId)) }

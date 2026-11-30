package leyline.mechanics.storied

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.types.SeatId
import leyline.testkit.FixturePinned
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/** Thorin Oakenshield's hidden ward {1} row, which carries its cost only in its text. */
private const val THORIN_WARD_ROW = 143868

private val THORIN_STORY_PUZZLE =
    """
    [metadata]
    Name:Thorin ward on client card data
    Goal:Demo
    Turns:3
    Difficulty:Easy
    Description:Thorin and two artifacts give an enduring story; Thorin grants ward 1.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanbattlefield=Thorin Oakenshield;Heraldic Banner;Patchwork Banner
    humanlibrary=Mountain;Mountain;Mountain
    ailibrary=Mountain;Mountain;Mountain
    """.trimIndent()

/**
 * Client card data carries Thorin's ward as a hidden row whose cost lives only in its text,
 * so the granted ward must resolve to that row without a mana cost to match.
 */
@FixturePinned
class StoriedWardClientCatalogTest :
    SessionTest({

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
            TestCardRegistry.ensureCardRegistered("Thorin Oakenshield")
            TestCardRegistry.ensureCardRegistered("Heraldic Banner")
            TestCardRegistry.ensureCardRegistered("Patchwork Banner")
        }

        session(
            "with an enduring story Thorin's ward is published on artifacts and creatures as his hidden ward row",
            puzzle = THORIN_STORY_PUZZLE,
        ) {
            val thorinIid = human.battlefield.iid("Thorin Oakenshield")
            val recipients =
                setOf(thorinIid, human.battlefield.iid("Heraldic Banner"), human.battlefield.iid("Patchwork Banner"))
            val wardGrants =
                bridge
                    .projectionStateSnapshot()
                    .persistentAnnotations.activeAnnotations.values
                    .filter { AnnotationType.AddAbility_af5a in it.typeList && it.affectorId == thorinIid }
            assertSoftly {
                checkNotNull(bridge.getPlayer(SeatId(1))).hasEnduringStory() shouldBe true
                wardGrants.flatMap { it.affectedIdsList }.toSet() shouldBe recipients
                wardGrants.map { it.detailInt("grpid") }.toSet() shouldBe setOf(THORIN_WARD_ROW)
            }
        }
    })

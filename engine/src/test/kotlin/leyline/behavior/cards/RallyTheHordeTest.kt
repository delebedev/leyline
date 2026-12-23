package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf

private data class RallyLibrary(
    val name: String,
    val library: String,
    val warriors: Int,
    val cardsLeft: Int,
)

/** Rally the Horde exiles three cards at a time until the third is a land or the library is empty. */
class RallyTheHordeTest :
    SessionTest({
        for (case in listOf(
            RallyLibrary("a land in third place", "Grizzly Bears;Grizzly Bears;Mountain;Grizzly Bears", warriors = 2, cardsLeft = 1),
            RallyLibrary("the library running out", "Grizzly Bears;Grizzly Bears;Grizzly Bears;Grizzly Bears", warriors = 4, cardsLeft = 0),
        )) {
            session(
                "Rally the Horde ends on ${case.name}",
                forgeCatalog = true,
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=Rally the Horde
                    humanbattlefield=Mountain;Mountain;Mountain;Mountain;Mountain;Mountain
                    humanlibrary=${case.library}
                    ailibrary=Forest;Forest;Forest;Forest
                    """.trimIndent(),
            ) {
                castSpellByName("Rally the Horde") shouldBe true
                passUntilResolved()

                assertSoftly {
                    "Rally the Horde" should beInGraveyardOf(human)
                    human.getZone(ZoneType.Battlefield).cards.count { it.isToken } shouldBe case.warriors
                    human.getZone(ZoneType.Library).size() shouldBe case.cardsLeft
                }
            }
        }
    })

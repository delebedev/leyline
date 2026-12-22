package leyline.session.zones

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.game.snapshot.FaceDown
import leyline.game.snapshot.FaceDownKind
import leyline.testkit.SessionTest

/** A puzzle can place a cloaked or manifested card on the battlefield as a face-down 2/2. */
class FaceDownPuzzleStateTest :
    SessionTest({

        for ((modifier, kind) in listOf("FaceDown:Cloaked" to FaceDownKind.Cloak, "FaceDown:Manifested" to FaceDownKind.Manifest)) {
            session(
                "a puzzle card with |$modifier loads face down as a 2/2",
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Grizzly Bears|$modifier
                    humanlibrary=Forest
                    ailibrary=Plains
                    """.trimIndent(),
            ) {
                val card = human.getZone(ZoneType.Battlefield).cards.single()
                val published = accumulator.objects[bridge.instanceId(card)].shouldNotBeNull()
                assertSoftly {
                    FaceDown.kind(card) shouldBe kind
                    published.power.value shouldBe 2
                    published.toughness.value shouldBe 2
                }
            }
        }
    })

package leyline.bridge.interaction

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.game.mapping.PromptIds

class SearchShapeTest :
    FunSpec({
        tags(UnitTag)

        test("a search's prompt names what it looks for") {
            assertSoftly {
                SearchShape.promptId("Land.Basic") shouldBe PromptIds.SEARCH_BASIC_LAND
                SearchShape.promptId("Basic") shouldBe PromptIds.SEARCH_BASIC_LAND
                SearchShape.promptId("Mountain.Basic") shouldBe PromptIds.SEARCH_BASIC_LAND
                SearchShape.promptId("Plains.Basic") shouldBe PromptIds.SEARCH_BASIC_PLAINS
                SearchShape.promptId("Forest.Basic+YouCtrl") shouldBe PromptIds.SEARCH_BASIC_LAND
                SearchShape.promptId("Island") shouldBe PromptIds.SEARCH_ISLAND
                SearchShape.promptId("Swamp") shouldBe PromptIds.SEARCH_SWAMP
                SearchShape.promptId("Mountain") shouldBe PromptIds.SEARCH_MOUNTAIN
                SearchShape.promptId("Card.Forest") shouldBe PromptIds.SEARCH_CARD
                SearchShape.promptId("Plains") shouldBe PromptIds.SEARCH_CARD
                SearchShape.promptId("Wizard") shouldBe PromptIds.SEARCH_CARD
                SearchShape.promptId("Plains.Basic,Swamp.Basic,Forest.Basic") shouldBe PromptIds.SEARCH_BASIC_LAND
                SearchShape.promptId("Creature") shouldBe PromptIds.SEARCH_CREATURE
                SearchShape.promptId("Creature.cmcLE2") shouldBe PromptIds.SEARCH_CREATURE
                SearchShape.promptId("Card") shouldBe PromptIds.SEARCH_CARD
                SearchShape.promptId("Card.namedArachnus Web") shouldBe PromptIds.SEARCH_CARD
                SearchShape.promptId("Land.Forest,Land.Plains") shouldBe PromptIds.SEARCH_CARD
                SearchShape.promptId("Land.Basic,Gate") shouldBe PromptIds.SEARCH_CARD
                SearchShape.promptId(null) shouldBe PromptIds.SEARCH_CARD
            }
        }
    })

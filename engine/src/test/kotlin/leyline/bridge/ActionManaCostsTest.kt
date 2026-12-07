package leyline.bridge

import forge.card.mana.ManaCost
import forge.card.mana.ManaCostParser
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.handoff.StrictPromptRefusalException
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class ActionManaCostsTest :
    FunSpec({

        tags(UnitTag)

        test("strict prompt refusal bypasses the defensive affordability fallback") {
            var fallbackCalled = false

            shouldThrow<StrictPromptRefusalException> {
                ActionManaCosts.affordabilityProbe(
                    probe = { throw StrictPromptRefusalException("unexpected prompt") },
                    fallback = {
                        fallbackCalled = true
                        false
                    },
                )
            }

            fallbackCalled shouldBe false
        }

        test("ordinary Forge failure uses the defensive affordability fallback") {
            ActionManaCosts.affordabilityProbe(
                probe = { error("unsupported cost") },
                fallback = { true },
            ) shouldBe true
        }

        test("each two-colour hybrid symbol kind is one requirement carrying both colours") {
            // protocol: Cast.two-color-hybrid
            val requirements = ActionManaCosts.forgeManaCostToRequirements(ManaCost(ManaCostParser("3 B/G B/G G/U")))

            requirements.map { it.colorList to it.count } shouldBe
                listOf(
                    listOf(ManaColor.Black_afc9, ManaColor.Green_afc9) to 2,
                    listOf(ManaColor.Green_afc9, ManaColor.Blue_afc9) to 1,
                    listOf(ManaColor.Generic) to 3,
                )
        }

        test("each Phyrexian symbol kind is one requirement carrying its colours then Phyrexian") {
            // protocol: Cast.phyrexian
            val requirements = ActionManaCosts.forgeManaCostToRequirements(ManaCost(ManaCostParser("1 B/P B/P G/W/P")))

            requirements.map { it.colorList to it.count } shouldBe
                listOf(
                    listOf(ManaColor.Black_afc9, ManaColor.Phyrexian_afc9) to 2,
                    listOf(ManaColor.Green_afc9, ManaColor.White_afc9, ManaColor.Phyrexian_afc9) to 1,
                    listOf(ManaColor.Generic) to 1,
                )
        }

        test("a Phyrexian symbol beside a two-generic hybrid is its own requirement") {
            val requirements = ActionManaCosts.forgeManaCostToRequirements(ManaCost(ManaCostParser("2/W R/P")))

            requirements.map { it.colorList to it.count } shouldContainExactlyInAnyOrder
                listOf(
                    listOf(ManaColor.TwoGeneric, ManaColor.White_afc9) to 1,
                    listOf(ManaColor.Red_afc9, ManaColor.Phyrexian_afc9) to 1,
                )
        }

        test("identical two-colour hybrid symbols beside a two-generic hybrid share one requirement") {
            val requirements = ActionManaCosts.forgeManaCostToRequirements(ManaCost(ManaCostParser("2/W R/W R/W")))

            requirements.map { it.colorList to it.count } shouldBe
                listOf(
                    listOf(ManaColor.TwoGeneric, ManaColor.White_afc9) to 1,
                    listOf(ManaColor.Red_afc9, ManaColor.White_afc9) to 2,
                )
        }
    })

package leyline.tooling.offerdiff

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import leyline.SimClientTag
import leyline.game.data.ForgeCardRepository

/** Builds one game per card and zone through the match connection, so it runs in the simclient lane. */
class CardPoolAffordabilityTest :
    FunSpec({
        tags(SimClientTag)

        val pool by lazy { CardPoolOfferDiff(ForgeCardRepository.open(), listOf(ZoneType.Hand, ZoneType.Battlefield)) }

        test("a Treasure-only alternative cost and a snow cost agree on every mana base") {
            val results = pool.runAffordability(listOf("Security Rhox", "Icehide Troll"))
            assertSoftly {
                results.map { "${it.card} ${it.zone}" } shouldContainExactly
                    listOf("Security Rhox Hand", "Security Rhox Battlefield", "Icehide Troll Hand", "Icehide Troll Battlefield")
                results.filter { it.error != null }.shouldBeEmpty()
                results.flatMap { it.disagreements }.shouldBeEmpty()
                // Both alternatives of the Rhox cast from hand and the Troll's snow ability were compared.
                results.single { it.card == "Security Rhox" && it.zone == ZoneType.Hand }.plays shouldBe 2
                results.single { it.card == "Icehide Troll" && it.zone == ZoneType.Battlefield }.plays shouldBe 1
            }
        }
    })

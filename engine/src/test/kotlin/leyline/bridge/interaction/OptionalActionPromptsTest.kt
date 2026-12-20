package leyline.bridge.interaction

import forge.game.ability.AbilityKey
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import leyline.bridge.handoff.OptionalActionPrompt
import leyline.testkit.Board
import leyline.testkit.BoardTest

class OptionalActionPromptsTest :
    BoardTest({
        lateinit var board: Board
        beforeEach { board = startWithBoard { _, _, _ -> } }

        fun card(name: String): Card = addCard(name, board.human, ZoneType.Battlefield)

        /** The ability the card's first trigger with [api] somewhere in its chain resolves. */
        fun triggered(
            name: String,
            api: ApiType,
        ): SpellAbility =
            card(name)
                .triggers
                .asSequence()
                .flatMap { generateSequence(it.ensureAbility()) { sa -> sa.subAbility } }
                .first { it.api == api }

        fun prompt(
            id: Int,
            number: Int? = null,
        ) = OptionalActionPrompt(id, number)

        test("an optional effect's prompt is its own question") {
            val cases =
                listOf(
                    // "When this creature enters, you may search your library for a basic land card..."
                    Triple("Environmental Scientist", ApiType.ChangeZone, prompt(1250)),
                    // "...a basic land card or a Desert card": the broadest true text.
                    Triple("Silver Deputy", ApiType.ChangeZone, prompt(11038)),
                    Triple("Graveshifter", ApiType.ChangeZone, prompt(1063)),
                    Triple("Patchwork Beastie", ApiType.Mill, prompt(8891)),
                    Triple("Deathcap Marionette", ApiType.Mill, prompt(6030)),
                    Triple("Mold Adder", ApiType.PutCounter, prompt(1402)),
                    Triple("Harnesser of Storms", ApiType.Dig, prompt(13207)),
                )
            assertSoftly {
                for ((name, api, expected) in cases) {
                    withClue(name) { OptionalActionPrompts.forEffect(triggered(name, api)) shouldBe expected }
                }
            }
        }

        test("a copy names what it copies") {
            val copy = triggered("Firebender Ascension", ApiType.CopySpellAbility)
            val attackTrigger = triggered("Stadium Tidalmage", ApiType.Discard)
            copy.rootAbility.setTriggeringObject(AbilityKey.SpellAbility, attackTrigger)
            OptionalActionPrompts.forEffect(copy) shouldBe prompt(15175)
        }

        test("an optional reveal of the one card looked at asks to reveal that card") {
            OptionalActionPrompts.forReveal(triggered("Traveling Botanist", ApiType.PeekAndReveal)) shouldBe prompt(3893)
        }

        test("an optional cost's prompt is the cost's own question") {
            fun cost(
                name: String,
                api: ApiType,
            ): OptionalActionPrompt? {
                val sa = triggered(name, api)
                return OptionalActionPrompts.forCost(sa.payCosts.costParts.single(), sa)
            }
            assertSoftly {
                // "...you may draw a card. If you do, discard a card."
                cost("Stadium Tidalmage", ApiType.Discard) shouldBe prompt(1001)
            }
        }

        test("a prompt naming another card carries it") {
            // "...you may sacrifice it. If you do, proliferate."
            val scamp = triggered("Cacophony Scamp", ApiType.Proliferate)
            OptionalActionPrompts.forCost(scamp.payCosts.costParts.single(), scamp) shouldBe
                OptionalActionPrompt(12211, card = scamp.hostCard)

            // "...you may tap or untap target creature": the question is the one that changes it.
            val tapOrUntap = triggered("Sewer-veillance Cam", ApiType.TapOrUntap)
            val target = addCard("Grizzly Bears", board.ai)
            tapOrUntap.targets.add(target)
            OptionalActionPrompts.forEffect(tapOrUntap) shouldBe OptionalActionPrompt(13947, card = target)
            target.tap(null, null)
            OptionalActionPrompts.forEffect(tapOrUntap) shouldBe OptionalActionPrompt(11874, card = target)
        }

        test("a count without a prompt of its own fills the plural prompt") {
            val mill = triggered("Deathcap Marionette", ApiType.Mill).also { it.putParam("NumCards", "5") }
            OptionalActionPrompts.forEffect(mill) shouldBe prompt(14697, 5)
        }

        test("an effect whose text no prompt states keeps the placeholder") {
            assertSoftly {
                // The draw belongs to the damaging creature's controller, not necessarily the deciding player.
                OptionalActionPrompts.forEffect(triggered("Gix, Yawgmoth Praetor", ApiType.Draw)) shouldBe null
                // The quest counter goes on the enchantment, not a +1/+1 counter.
                OptionalActionPrompts.forEffect(triggered("Firebender Ascension", ApiType.PutCounter)) shouldBe null
            }
        }
    })

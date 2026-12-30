package leyline.bridge.interaction

import forge.game.ability.AbilityKey
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.cost.Cost
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.bridge.handoff.OptionalActionPrompt
import leyline.game.mapping.PromptIds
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

        test("a fixed-only offer does not invent a variable payment") {
            assertSoftly {
                OptionalPromptCatalog.payEnergy(1) shouldBe prompt(1151)
                OptionalPromptCatalog.payEnergy(2) shouldBe prompt(1150)
                OptionalPromptCatalog.payEnergy(3) shouldBe null
                OptionalPromptCatalog.payLife(0) shouldBe null
                OptionalPromptCatalog.payLife(4) shouldBe prompt(8167, 4)
            }
        }

        test("an optional effect's prompt is its own question") {
            val cases =
                listOf(
                    // "When this creature enters, you may search your library for a basic land card..."
                    Triple("Environmental Scientist", ApiType.ChangeZone, prompt(PromptIds.OPTIONAL_SEARCH_BASIC_LAND)),
                    // "...you may search your library for a basic Plains card...": still a basic land card.
                    Triple("Ambitious Farmhand", ApiType.ChangeZone, prompt(PromptIds.OPTIONAL_SEARCH_BASIC_LAND)),
                    // "...a basic land card or a Desert card": the broadest true text.
                    Triple("Silver Deputy", ApiType.ChangeZone, prompt(PromptIds.OPTIONAL_SEARCH_CARD)),
                    Triple("Yavimaya Elder", ApiType.ChangeZone, prompt(1235)),
                    Triple("Fierce Empath", ApiType.ChangeZone, prompt(2545)),
                    Triple("Eternal Witness", ApiType.ChangeZone, prompt(1355)),
                    Triple("Treasure Hunter", ApiType.ChangeZone, prompt(1860)),
                    Triple("Spinner of Souls", ApiType.DigUntil, prompt(13399)),
                    Triple("Graveshifter", ApiType.ChangeZone, prompt(PromptIds.OPTIONAL_RETURN_CREATURE_TO_HAND)),
                    Triple("Patchwork Beastie", ApiType.Mill, prompt(PromptIds.OPTIONAL_MILL_1)),
                    Triple("Deathcap Marionette", ApiType.Mill, prompt(PromptIds.OPTIONAL_MILL_2)),
                    Triple("Mold Adder", ApiType.PutCounter, prompt(PromptIds.OPTIONAL_PLUS_ONE_COUNTER_ON_IT)),
                    Triple("Harnesser of Storms", ApiType.Dig, prompt(PromptIds.OPTIONAL_EXILE_TOP_CARD)),
                    Triple("Balin, Loremaster", ApiType.Discard, prompt(PromptIds.OPTIONAL_DISCARD_HAND)),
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
            OptionalActionPrompts.forEffect(copy) shouldBe prompt(PromptIds.OPTIONAL_COPY_ABILITY)
        }

        test("a spell copy and an unspecified copy have distinct questions") {
            val copy = triggered("Swarm Intelligence", ApiType.CopySpellAbility)
            OptionalActionPrompts.forEffect(copy) shouldBe prompt(9117)
            val spell = addCard("Shock", board.human, ZoneType.Hand).firstSpellAbility
            copy.rootAbility.setTriggeringObject(AbilityKey.SpellAbility, spell)
            OptionalActionPrompts.forEffect(copy) shouldBe prompt(1215)
        }

        test("only the single card Forge shows can be a reveal recipient") {
            val peek = triggered("Traveling Botanist", ApiType.PeekAndReveal)
            val land = addCard("Island", board.human, ZoneType.Library)
            OptionalActionPrompts.forReveal(peek, land) shouldBe OptionalActionPrompt(3893, card = land)
            OptionalActionPrompts.forReveal(peek, null) shouldBe null
            peek.putParam("PeekAmount", "2")
            OptionalActionPrompts.forReveal(peek, land) shouldBe null
        }

        test("an optional cost's prompt is the cost's own question") {
            // "...you may draw a card. If you do, discard a card."
            val tidalmage = triggered("Stadium Tidalmage", ApiType.Discard)
            OptionalActionPrompts.forCost(tidalmage.payCosts.costParts.single(), tidalmage, board.human) shouldBe
                prompt(PromptIds.OPTIONAL_DRAW_1)
            // "...you may discard your hand. If you do, draw a card for each of that spell's colors."
            val regent = triggered("Moonveil Regent", ApiType.Draw)
            OptionalActionPrompts.forTrigger(regent, board.human) shouldBe prompt(PromptIds.OPTIONAL_DISCARD_HAND)
        }

        test("a draw cost asks to draw only the player who draws") {
            // "...defending player may have you draw a card": the defending player pays, the attacker draws.
            val heavy = triggered("Shakedown Heavy", ApiType.Untap).also { it.setActivatingPlayer(board.human) }
            val draw = Cost(heavy.getParam("UnlessCost"), true).costParts.single()
            assertSoftly {
                OptionalActionPrompts.forCost(draw, heavy, board.ai) shouldBe null
                OptionalActionPrompts.forCost(draw, heavy, board.human) shouldBe prompt(PromptIds.OPTIONAL_DRAW_1)
            }
        }

        test("an optional trigger with a cost is asked by its cost, never by its effect") {
            // "...you may sacrifice Dreamcatcher. If you do, draw a card."
            val dreamcatcher = triggered("Dreamcatcher", ApiType.Draw)
            // "...you may pay 1 life. If you do, draw a card."
            val spoils = triggered("Raiders' Spoils", ApiType.Draw)
            // A cost of mana and another part has no one question.
            val mixed = triggered("Raiders' Spoils", ApiType.Draw).also { it.payCosts = Cost("1 PayLife<1>", true) }
            assertSoftly {
                OptionalActionPrompts.forTrigger(dreamcatcher, board.human) shouldBe
                    OptionalActionPrompt(12211, card = dreamcatcher.hostCard)
                OptionalActionPrompts.forTrigger(spoils, board.human) shouldBe prompt(PromptIds.OPTIONAL_PAY_1_LIFE)
                OptionalActionPrompts.forTrigger(mixed, board.human) shouldBe null
                // Without a cost the effect is the question.
                OptionalActionPrompts.forTrigger(triggered("Patchwork Beastie", ApiType.Mill), board.human) shouldBe
                    prompt(PromptIds.OPTIONAL_MILL_1)
            }
        }

        test("a prompt naming another card carries it") {
            // "...you may sacrifice it. If you do, proliferate."
            val scamp = triggered("Cacophony Scamp", ApiType.Proliferate)
            OptionalActionPrompts.forTrigger(scamp, board.human) shouldBe
                OptionalActionPrompt(12211, card = scamp.hostCard)

            // "...you may tap or untap target creature": the question is the one that changes it.
            val tapOrUntap = triggered("Sewer-veillance Cam", ApiType.TapOrUntap)
            val target = addCard("Grizzly Bears", board.ai)
            tapOrUntap.targets.add(target)
            OptionalActionPrompts.forEffect(tapOrUntap) shouldBe OptionalActionPrompt(PromptIds.OPTIONAL_TAP_IT, card = target)
            target.tap(null, null)
            OptionalActionPrompts.forEffect(tapOrUntap) shouldBe OptionalActionPrompt(PromptIds.OPTIONAL_UNTAP_IT, card = target)
        }

        test("a defined card's move or transform outside its prompt's shape has no prompt") {
            // "...you may return Dovin's Acuity to its owner's hand": Defined$ Self, Battlefield to Hand.
            fun acuity(vararg params: Pair<String, String>) =
                triggered("Dovin's Acuity", ApiType.ChangeZone).also { sa ->
                    sa.setActivatingPlayer(board.human)
                    params.forEach { (k, v) -> sa.putParam(k, v) }
                }

            fun vincent(vararg params: Pair<String, String>) =
                triggered("Vincent Valentine", ApiType.SetState).also { sa -> params.forEach { (k, v) -> sa.putParam(k, v) } }
            assertSoftly {
                // Inside the guards, each asks its own question.
                val returnItself = acuity()
                OptionalActionPrompts.forEffect(returnItself) shouldBe
                    OptionalActionPrompt(PromptIds.OPTIONAL_RETURN_ITSELF_TO_HAND, card = returnItself.hostCard)
                OptionalActionPrompts.forEffect(acuity("Destination" to "Graveyard")).shouldNotBeNull().promptId shouldBe
                    PromptIds.OPTIONAL_PUT_IT_INTO_GRAVEYARD
                OptionalActionPrompts.forEffect(vincent()).shouldNotBeNull().promptId shouldBe PromptIds.OPTIONAL_TRANSFORM_IT
                // An exile out of a library is the top-card question, not "Exile it?".
                OptionalActionPrompts.forEffect(acuity("Origin" to "Library", "Destination" to "Exile")) shouldBe null
                // "Put it into your graveyard?" is false when the deciding player doesn't own the card.
                OptionalActionPrompts.forEffect(acuity("Destination" to "Graveyard").also { it.setActivatingPlayer(board.ai) }) shouldBe
                    null
                // A return to hand from anywhere but the battlefield.
                OptionalActionPrompts.forEffect(acuity("Origin" to "Graveyard")) shouldBe null
                // Transform applies only to the card itself, and only by transforming.
                OptionalActionPrompts.forEffect(vincent("Mode" to "Flip")) shouldBe null
                OptionalActionPrompts.forEffect(vincent("Defined" to "Targeted")) shouldBe null
            }
        }

        test("only a return of itself instead of learning asks Retriever Phoenix's question") {
            val learn = card("Retriever Phoenix").replacementEffects.single()
            assertSoftly {
                OptionalActionPrompts.forReplacement(learn) shouldBe prompt(PromptIds.OPTIONAL_RETURN_INSTEAD_OF_LEARNING)
                learn.overridingAbility.putParam("Destination", "Hand")
                OptionalActionPrompts.forReplacement(learn) shouldBe null
            }
        }

        test("optional life gain uses its fixed question or sends the amount separately") {
            val gain = triggered("Suture Priest", ApiType.GainLife)

            fun offer(n: Int): OptionalActionPrompt? {
                gain.putParam("LifeAmount", n.toString())
                return OptionalActionPrompts.forEffect(gain)
            }

            assertSoftly {
                offer(0) shouldBe null
                offer(1) shouldBe prompt(1056)
                offer(2) shouldBe prompt(1191)
                offer(3) shouldBe prompt(1955)
                offer(4) shouldBe prompt(13172, 4)
                OptionalActionPrompts.forEffect(triggered("Fangren Marauder", ApiType.GainLife)) shouldBe prompt(13172, 5)
            }
        }

        test("a counter offer counts on its source without naming a recipient") {
            val counters = triggered("Mold Adder", ApiType.PutCounter)
            OptionalActionPrompts.forEffect(counters) shouldBe prompt(1402)
            counters.putParam("CounterNum", "3")
            OptionalActionPrompts.forEffect(counters) shouldBe prompt(6378, 3)
            counters.putParam("CounterNum", "0")
            OptionalActionPrompts.forEffect(counters) shouldBe null
        }

        test("a count without a prompt of its own fills the plural prompt") {
            val mill = triggered("Deathcap Marionette", ApiType.Mill).also { it.putParam("NumCards", "5") }
            OptionalActionPrompts.forEffect(mill) shouldBe prompt(PromptIds.OPTIONAL_MILL_N, 5)
        }

        test("an effect whose text no prompt states has no prompt") {
            assertSoftly {
                // The draw belongs to the damaging creature's controller, not necessarily the deciding player.
                OptionalActionPrompts.forEffect(triggered("Gix, Yawgmoth Praetor", ApiType.Draw)) shouldBe null
                // The quest counter goes on the enchantment, not a +1/+1 counter.
                OptionalActionPrompts.forEffect(triggered("Firebender Ascension", ApiType.PutCounter)) shouldBe null
            }
        }
    })

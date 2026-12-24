package leyline.game.bundle

import forge.game.card.Card
import forge.game.combat.Combat
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.Board
import leyline.testkit.BoardTest
import wotc.mtgo.gre.external.messaging.Messages.BlockWarningType
import wotc.mtgo.gre.external.messaging.Messages.DeclareBlockersReq

/** An AI attack with every one of [attackers] on [blockers], asked with (blocker to attacker) names. */
private class BlockBoard(
    private val board: Board,
) {
    fun ask(vararg blocks: Pair<String, String>): DeclareBlockersReq =
        RequestBuilder.buildDeclareBlockersReq(
            board.game,
            board.human,
            board.bridge,
            blocks.groupBy({ id(it.first) }, { id(it.second) }),
        )

    fun id(name: String): Int = board.bridge.instanceId(card(name))

    fun card(name: String): Card = (board.human.creaturesInPlay + board.ai.creaturesInPlay).single { it.name == name }

    fun required(request: DeclareBlockersReq): Set<String> =
        request.blockersList.filter { it.mustBlock }.mapTo(mutableSetOf()) { name(it.blockerInstanceId) }

    fun warned(request: DeclareBlockersReq): Set<Pair<String, BlockWarningType>> =
        request.blockWarningsList.mapTo(mutableSetOf()) { name(it.instanceId) to it.type }

    private fun name(id: Int): String =
        (board.human.creaturesInPlay + board.ai.creaturesInPlay)
            .single {
                board.bridge.instanceId(it) == id
            }.name
}

class RequestBuilderTest :
    BoardTest({
        test("three-blocker minimum warns for one or two assignments and clears at zero or three") {
            val board =
                startWithBoard { game, human, ai ->
                    val attacker = addCard("Pathrazer of Ulamog", ai, ZoneType.Battlefield)
                    addCard("Walking Corpse", human, ZoneType.Battlefield)
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                    addCard("Runeclaw Bear", human, ZoneType.Battlefield)
                    game.phaseHandler.combat = Combat(ai).apply { addAttacker(attacker, human) }
                }
            val attacker = board.ai.battlefield.card("Pathrazer of Ulamog")
            val attackerId = board.bridge.instanceId(attacker)
            val blockers =
                listOf("Walking Corpse", "Grizzly Bears", "Runeclaw Bear")
                    .map { board.bridge.instanceId(board.human.battlefield.card(it)) }
            for (count in 0..3) {
                val assignments = blockers.take(count).associateWith { listOf(attackerId) }
                val request = RequestBuilder.buildDeclareBlockersReq(board.game, board.human, board.bridge, assignments)
                assertSoftly {
                    request.hasRestrictions shouldBe true
                    request.blockWarningsCount shouldBe if (count in 1..2) 1 else 0
                    request.blockWarningsList.forEach { warning ->
                        warning.instanceId shouldBe attackerId
                        warning.type shouldBe BlockWarningType.InsufficientBlockers
                        warning.warningPromptId shouldBe 117
                    }
                }
            }
        }

        test("ordinary single block needs no minimum-blocker warning") {
            val board =
                startWithBoard { game, human, ai ->
                    val attacker = addCard("Centaur Courser", ai, ZoneType.Battlefield)
                    addCard("Walking Corpse", human, ZoneType.Battlefield)
                    game.phaseHandler.combat = Combat(ai).apply { addAttacker(attacker, human) }
                }
            val blockerId = board.bridge.instanceId(board.human.battlefield.card("Walking Corpse"))
            val attackerId = board.bridge.instanceId(board.ai.battlefield.card("Centaur Courser"))
            val request =
                RequestBuilder.buildDeclareBlockersReq(
                    board.game,
                    board.human,
                    board.bridge,
                    mapOf(
                        blockerId to listOf(attackerId),
                    ),
                )
            request.blockWarningsCount shouldBe 0
        }

        fun attack(
            attackers: List<String>,
            blockers: List<String>,
            prepare: (Card) -> Unit = {},
        ) = BlockBoard(
            startWithBoard { game, human, ai ->
                blockers.forEach { addCard(it, human, ZoneType.Battlefield) }
                val attacking = attackers.map { addCard(it, ai, ZoneType.Battlefield) }
                prepare(attacking.first())
                game.phaseHandler.combat = Combat(ai).apply { attacking.forEach { addAttacker(it, human) } }
            },
        )

        fun lured(vararg blockers: String) =
            attack(listOf("Colossal Dreadmaw", "Craw Wurm"), blockers.toList()) {
                it.addHiddenExtrinsicKeywords(1L, 0L, listOf("All creatures able to block CARDNAME do so."))
            }

        test("a lure names its attacker and every creature that does not block it yet") {
            val board = lured("Grizzly Bears", "Savannah Lions")
            val byAll = "Colossal Dreadmaw" to BlockWarningType.MustBeBlockedByAll
            val none = board.ask()
            val one = board.ask("Grizzly Bears" to "Colossal Dreadmaw")
            val wrong = board.ask("Grizzly Bears" to "Craw Wurm", "Savannah Lions" to "Colossal Dreadmaw")
            val both = board.ask("Grizzly Bears" to "Colossal Dreadmaw", "Savannah Lions" to "Colossal Dreadmaw")
            assertSoftly {
                listOf(none, one, wrong, both).forEach {
                    it.hasRequirements shouldBe true
                    board.required(it) shouldBe setOf("Grizzly Bears", "Savannah Lions")
                }
                board.warned(none) shouldBe
                    setOf(byAll, "Grizzly Bears" to BlockWarningType.MustBlock, "Savannah Lions" to BlockWarningType.MustBlock)
                board.warned(one) shouldBe setOf(byAll, "Savannah Lions" to BlockWarningType.MustBlock)
                board.warned(wrong) shouldBe setOf(byAll, "Grizzly Bears" to BlockWarningType.MustBlock)
                board.warned(both) shouldBe emptySet()
            }
        }

        // protocol: DeclareBlockersReq.must-block-rows, DeclareBlockersReq.must-block-echo
        test("an attacker that must be blocked marks each creature able to until one blocks it") {
            val board = attack(listOf("Gaea's Protector", "Craw Wurm"), listOf("Grizzly Bears", "Savannah Lions"))
            val none = board.ask()
            val met = board.ask("Grizzly Bears" to "Gaea's Protector")
            assertSoftly {
                none.hasRequirements shouldBe true
                board.required(none) shouldBe setOf("Grizzly Bears", "Savannah Lions")
                board.warned(none) shouldBe setOf("Gaea's Protector" to BlockWarningType.MustBeBlocked)
                none.blockWarningsList.single().warningPromptId shouldBe 121
                board.required(met) shouldBe setOf("Grizzly Bears")
                board.warned(met) shouldBe emptySet()
            }
        }

        test("a creature that blocks each combat is named until it blocks any attacker") {
            val board = attack(listOf("Colossal Dreadmaw", "Craw Wurm"), listOf("Razorgrass Screen", "Grizzly Bears"))
            val screen = setOf("Razorgrass Screen" to BlockWarningType.MustBlock)
            val none = board.ask()
            val other = board.ask("Grizzly Bears" to "Craw Wurm")
            val met = board.ask("Razorgrass Screen" to "Craw Wurm")
            assertSoftly {
                listOf(none, other, met).forEach { board.required(it) shouldBe setOf("Razorgrass Screen") }
                board.warned(none) shouldBe screen
                none.blockWarningsList.single().warningPromptId shouldBe 125
                board.warned(other) shouldBe screen
                board.warned(met) shouldBe emptySet()
            }
        }

        test("a creature told to block one attacker is asked for that attacker only") {
            val board = attack(listOf("Colossal Dreadmaw", "Craw Wurm"), listOf("Grizzly Bears", "Savannah Lions"))
            board.card("Grizzly Bears").addMustBlockCard(1L, board.card("Craw Wurm"))
            val none = board.ask()
            val wrong = board.ask("Grizzly Bears" to "Colossal Dreadmaw")
            assertSoftly {
                listOf(none, wrong).forEach {
                    board.required(it) shouldBe setOf("Grizzly Bears")
                    board.warned(it) shouldBe setOf("Craw Wurm" to BlockWarningType.MustBeBlocked)
                }
                board.warned(board.ask("Grizzly Bears" to "Craw Wurm")) shouldBe emptySet()
            }
        }

        test("a creature that blocks each combat is named when its only attacker takes one blocker") {
            val board = attack(listOf("Ironhoof Ox"), listOf("Razorgrass Screen", "Grizzly Bears"))
            val none = board.ask()
            assertSoftly {
                board.required(none) shouldBe setOf("Razorgrass Screen")
                board.warned(none) shouldBe setOf("Razorgrass Screen" to BlockWarningType.MustBlock)
                board.warned(board.ask("Razorgrass Screen" to "Ironhoof Ox")) shouldBe emptySet()
                board.warned(board.ask("Grizzly Bears" to "Ironhoof Ox")) shouldBe emptySet()
            }
        }

        test("a creature told to block an attacker with menace is asked for it while another can join") {
            val board = attack(listOf("Boggart Brute", "Craw Wurm"), listOf("Grizzly Bears", "Savannah Lions"))
            board.card("Grizzly Bears").addMustBlockCard(1L, board.card("Boggart Brute"))
            val none = board.ask()
            assertSoftly {
                board.required(none) shouldBe setOf("Grizzly Bears")
                board.warned(none) shouldBe setOf("Boggart Brute" to BlockWarningType.MustBeBlocked)
                val both = board.ask("Grizzly Bears" to "Boggart Brute", "Savannah Lions" to "Boggart Brute")
                board.required(both) shouldBe setOf("Grizzly Bears")
                both.hasRequirements shouldBe true
                board.warned(both) shouldBe emptySet()
            }
        }

        test("a refusal over too few blockers names no creature that Forge does not require") {
            val board =
                attack(
                    listOf("Boggart Brute", "Alley Strangler"),
                    listOf("Grizzly Bears", "Savannah Lions", "Walking Corpse", "Hill Giant"),
                )
            board.card("Grizzly Bears").addMustBlockCard(1L, board.card("Boggart Brute"))
            val request =
                board.ask("Savannah Lions" to "Boggart Brute", "Walking Corpse" to "Boggart Brute", "Hill Giant" to "Alley Strangler")
            assertSoftly {
                board.required(request) shouldBe emptySet()
                board.warned(request) shouldBe setOf("Alley Strangler" to BlockWarningType.InsufficientBlockers)
            }
        }

        test("a required creature on another attacker is named although every other block stands") {
            val board =
                attack(
                    listOf("Boggart Brute", "Craw Wurm", "Colossal Dreadmaw"),
                    listOf("Grizzly Bears", "Savannah Lions", "Walking Corpse"),
                )
            board.card("Grizzly Bears").addMustBlockCard(1L, board.card("Boggart Brute"))
            val request =
                board.ask("Grizzly Bears" to "Craw Wurm", "Savannah Lions" to "Craw Wurm", "Walking Corpse" to "Colossal Dreadmaw")
            assertSoftly {
                board.required(request) shouldBe setOf("Grizzly Bears")
                board.warned(request) shouldBe setOf("Boggart Brute" to BlockWarningType.MustBeBlocked)
            }
        }

        test("two attackers that must each be blocked take one creature each") {
            val board =
                attack(listOf("Gaea's Protector", "Craw Wurm"), listOf("Grizzly Bears", "Savannah Lions", "Walking Corpse"))
            board.card("Craw Wurm").addHiddenExtrinsicKeywords(1L, 0L, listOf("CARDNAME must be blocked if able."))
            val wurm = "Craw Wurm" to BlockWarningType.MustBeBlocked
            assertSoftly {
                board.warned(board.ask()) shouldBe setOf("Gaea's Protector" to BlockWarningType.MustBeBlocked, wurm)
                board.warned(board.ask("Grizzly Bears" to "Gaea's Protector")) shouldBe setOf(wurm)
                board.warned(board.ask("Grizzly Bears" to "Gaea's Protector", "Savannah Lions" to "Craw Wurm")) shouldBe emptySet()
            }
        }

        test("a lure beside an attacker that must be blocked binds every creature only to the lure") {
            val board = lured("Grizzly Bears", "Savannah Lions")
            board.card("Craw Wurm").addHiddenExtrinsicKeywords(1L, 0L, listOf("CARDNAME must be blocked if able."))
            board.warned(board.ask()) shouldBe
                setOf(
                    "Colossal Dreadmaw" to BlockWarningType.MustBeBlockedByAll,
                    "Craw Wurm" to BlockWarningType.MustBeBlocked,
                    "Grizzly Bears" to BlockWarningType.MustBlock,
                    "Savannah Lions" to BlockWarningType.MustBlock,
                )
        }

        test("an attacker one creature must block is not a lure, whoever else blocks it") {
            val told = attack(listOf("Craw Wurm"), listOf("Grizzly Bears", "Savannah Lions"))
            told.card("Grizzly Bears").addMustBlockCard(1L, told.card("Craw Wurm"))
            val exactlyOne = attack(listOf("Nacatl War-Pride"), listOf("Grizzly Bears", "Savannah Lions", "Walking Corpse"))
            assertSoftly {
                told.warned(told.ask("Savannah Lions" to "Craw Wurm")) shouldBe setOf("Craw Wurm" to BlockWarningType.MustBeBlocked)
                exactlyOne.warned(exactlyOne.ask()) shouldBe setOf("Nacatl War-Pride" to BlockWarningType.MustBeBlocked)
            }
        }

        test("a lure that also told one creature to block it still names every creature") {
            val board = lured("Grizzly Bears", "Savannah Lions")
            board.card("Grizzly Bears").addMustBlockCard(1L, board.card("Colossal Dreadmaw"))
            board.warned(board.ask()) shouldBe
                setOf(
                    "Colossal Dreadmaw" to BlockWarningType.MustBeBlockedByAll,
                    "Grizzly Bears" to BlockWarningType.MustBlock,
                    "Savannah Lions" to BlockWarningType.MustBlock,
                )
        }

        test("a lure every creature blocks is not named beside an attacker one of them was told to block") {
            val board = lured("Grizzly Bears", "Savannah Lions")
            board.card("Grizzly Bears").addMustBlockCard(1L, board.card("Craw Wurm"))
            board.warned(board.ask("Grizzly Bears" to "Colossal Dreadmaw", "Savannah Lions" to "Colossal Dreadmaw")) shouldBe
                setOf("Craw Wurm" to BlockWarningType.MustBeBlocked)
        }

        test("a creature that can't block without others is named until the blockers it needs join it") {
            val board = attack(listOf("Colossal Dreadmaw", "Craw Wurm"), listOf("Mogg Flunkies", "Orcish Conscripts", "Okk", "Hill Giant"))

            fun alone(vararg names: String) = names.mapTo(mutableSetOf()) { it to BlockWarningType.CannotBlockAlone }

            fun blocking(vararg names: String) = board.ask(*names.map { it to "Colossal Dreadmaw" }.toTypedArray())
            val flunkies = blocking("Mogg Flunkies")
            assertSoftly {
                board.ask().hasRestrictions shouldBe true
                board.warned(board.ask()) shouldBe emptySet()
                board.warned(flunkies) shouldBe alone("Mogg Flunkies")
                flunkies.blockWarningsList.single().warningPromptId shouldBe 119
                board.warned(blocking("Mogg Flunkies", "Hill Giant")) shouldBe emptySet()
                board.warned(blocking("Orcish Conscripts", "Okk")) shouldBe alone("Orcish Conscripts", "Okk")
                board.warned(blocking("Orcish Conscripts", "Mogg Flunkies", "Hill Giant")) shouldBe emptySet()
                board.warned(blocking("Okk", "Hill Giant")) shouldBe alone("Okk")
            }
        }

        test("a creature that needs a stronger one beside it is free once that one blocks") {
            val board = attack(listOf("Colossal Dreadmaw"), listOf("Okk", "Craw Wurm"))
            board.warned(board.ask("Okk" to "Colossal Dreadmaw", "Craw Wurm" to "Colossal Dreadmaw")) shouldBe emptySet()
        }

        test("a limit on blockers names each creature over it, on whichever attacker") {
            val one = attack(listOf("Colossal Dreadmaw", "Craw Wurm"), listOf("Silent Arbiter", "Grizzly Bears", "Hill Giant"))
            val none = attack(listOf("Colossal Dreadmaw"), listOf("Grizzly Bears", "Hill Giant"))
            val over = one.ask("Grizzly Bears" to "Colossal Dreadmaw", "Hill Giant" to "Craw Wurm")
            assertSoftly {
                one.ask().hasRestrictions shouldBe true
                one.warned(one.ask("Grizzly Bears" to "Colossal Dreadmaw")) shouldBe emptySet()
                one.warned(over) shouldBe setOf("Hill Giant" to BlockWarningType.None_a071)
                over.blockWarningsList.single().warningPromptId shouldBe 0
                none.ask().hasRestrictions shouldBe false
                none.warned(none.ask("Grizzly Bears" to "Colossal Dreadmaw", "Hill Giant" to "Colossal Dreadmaw")) shouldBe emptySet()
            }
        }

        test("a creature that cannot block the lured attacker is not required, and no requirement leaves no mark") {
            val lured =
                attack(listOf("Air Elemental", "Craw Wurm"), listOf("Grizzly Bears")) {
                    it.addHiddenExtrinsicKeywords(1L, 0L, listOf("All creatures able to block CARDNAME do so."))
                }
            val plain = attack(listOf("Craw Wurm"), listOf("Grizzly Bears"))
            assertSoftly {
                listOf(lured, plain).forEach { board ->
                    listOf(board.ask(), board.ask("Grizzly Bears" to "Craw Wurm")).forEach {
                        it.hasRequirements shouldBe false
                        board.required(it) shouldBe emptySet()
                        it.blockWarningsCount shouldBe 0
                    }
                }
            }
        }
    })

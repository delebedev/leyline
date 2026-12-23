package leyline.bridge.coord

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.handoff.DeclarationAnswer
import leyline.bridge.handoff.PendingActionKind
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.handoff.Target
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.ForgePlayerId

class RuntimeCombatWindowTest :
    FunSpec({
        tags(UnitTag)

        test("echo membership follows the offered rows even when another attacker can be blocked") {
            val window = handles(attackOptions = mapOf(101 to setOf(0, 7)))
            assertSoftly {
                window.legalAttackerInstanceIds() shouldBe setOf(101)
                window.legalBlockerInstanceIds() shouldBe setOf(201)
                window.nextBlockers(DeclarationAnswer.Blockers.of(mapOf(201 to listOf(102)))) shouldBe mapOf(201 to listOf(102))
            }
        }

        test("attacker and blocker selections update iteratively behind the runtime interface") {
            val handles = handles()

            val firstAttack =
                DeclarationAnswer.Attackers.of(
                    attackerInstanceIds = listOf(101),
                    defenderByAttacker = mapOf(101 to DeclarationAnswer.Target.Player(2)),
                )
            val firstSelection = checkNotNull(handles.nextAttackers(firstAttack))
            firstSelection.keys shouldBe setOf(101)
            handles.replaceAttackers(firstSelection)
            handles.selectedAttackerInstanceIds() shouldBe listOf(101)

            val secondAttack =
                DeclarationAnswer.Attackers.of(
                    attackerInstanceIds = listOf(101, 102),
                    defenderByAttacker = mapOf(102 to DeclarationAnswer.Target.Player(2)),
                )
            handles.replaceAttackers(checkNotNull(handles.nextAttackers(secondAttack)))
            handles.selectedAttackerInstanceIds() shouldBe listOf(102)

            val firstBlock = DeclarationAnswer.Blockers.of(mapOf(201 to listOf(102)))
            handles.replaceBlockers(checkNotNull(handles.nextBlockers(firstBlock)))
            handles.selectedBlockAssignments() shouldBe mapOf(201 to listOf(102))
            handles.replaceBlockers(checkNotNull(handles.nextBlockers(DeclarationAnswer.Blockers.of(emptyMap(), listOf(201)))))
            handles.selectedBlockAssignments() shouldBe emptyMap()
        }

        test("a blocker that may block several attackers takes them one row at a time or as a whole selection") {
            val window = handles(maxAttackersByBlocker = mapOf(201 to 2))

            fun answer(vararg attackers: Int) =
                checkNotNull(window.nextBlockers(DeclarationAnswer.Blockers.of(mapOf(201 to attackers.toList()))))
                    .also(window::replaceBlockers)

            assertSoftly {
                answer(101) shouldBe mapOf(201 to listOf(101))
                answer(102) shouldBe mapOf(201 to listOf(101, 102))
                answer(102) shouldBe mapOf(201 to listOf(102))
                answer(101, 102) shouldBe mapOf(201 to listOf(101, 102))
                window.nextBlockers(DeclarationAnswer.Blockers.of(mapOf(201 to listOf(101, 101)))).shouldBeNull()
            }
        }

        test("a blocker that blocks one creature is reassigned by a row naming another attacker") {
            val window = handles()
            window.replaceBlockers(checkNotNull(window.nextBlockers(DeclarationAnswer.Blockers.of(mapOf(201 to listOf(101))))))
            window.nextBlockers(DeclarationAnswer.Blockers.of(mapOf(201 to listOf(102)))) shouldBe mapOf(201 to listOf(102))
            window.nextBlockers(DeclarationAnswer.Blockers.of(mapOf(201 to listOf(101, 102)))).shouldBeNull()
        }

        test("combat runtime rejects duplicate, unknown, illegal, and wrong-kind declarations") {
            val handles = handles()

            assertSoftly {
                handles.nextAttackers(DeclarationAnswer.Attackers.of(listOf(101, 101))).shouldBeNull()
                handles.nextAttackers(DeclarationAnswer.Attackers.of(listOf(999))).shouldBeNull()
                handles
                    .nextAttackers(
                        DeclarationAnswer.Attackers.of(
                            listOf(101),
                            attackAlternativeByAttacker = mapOf(101 to 99),
                            defenderByAttacker = mapOf(101 to DeclarationAnswer.Target.Player(2)),
                        ),
                    ).shouldBeNull()
                handles.nextBlockers(DeclarationAnswer.Blockers.of(mapOf(999 to listOf(101)))).shouldBeNull()
                handles.nextBlockers(DeclarationAnswer.Blockers.of(mapOf(201 to listOf(999)))).shouldBeNull()
                handles.resolveDeclaration(PendingActionKind.PRIORITY).shouldBeNull()
            }
        }

        test("auto-declare sends every attacker at the named recipient and rejects an unknown one") {
            val handles = handles()
            val walker =
                checkNotNull(
                    handles.nextAttackers(
                        DeclarationAnswer.Attackers.of(
                            attackerInstanceIds = emptyList(),
                            autoDeclare = true,
                            autoDeclareTarget = DeclarationAnswer.Target.Planeswalker(301),
                        ),
                    ),
                )
            assertSoftly {
                walker.keys shouldBe setOf(101, 102)
                walker.values.map { it.damageRecipient.planeswalkerInstanceId }.distinct() shouldBe listOf(301)
                handles
                    .nextAttackers(
                        DeclarationAnswer.Attackers.of(
                            attackerInstanceIds = emptyList(),
                            autoDeclare = true,
                            autoDeclareTarget = DeclarationAnswer.Target.Planeswalker(999),
                        ),
                    ).shouldBeNull()
                checkNotNull(handles.nextAttackers(DeclarationAnswer.Attackers.of(emptyList(), autoDeclare = true)))
                    .values
                    .map { it.damageRecipient.playerSystemSeatId }
                    .distinct() shouldBe listOf(2)
                handles(defaultDefender = null)
                    .nextAttackers(DeclarationAnswer.Attackers.of(emptyList(), autoDeclare = true))
                    .shouldBeNull()
            }
        }

        test("resolved player recipients use the retained Forge player identity") {
            val handles = handles()
            val answer =
                DeclarationAnswer.Attackers.of(
                    attackerInstanceIds = listOf(101),
                    defenderByAttacker = mapOf(101 to DeclarationAnswer.Target.Player(2)),
                )
            handles.replaceAttackers(checkNotNull(handles.nextAttackers(answer)))

            val declaration = handles.resolveDeclaration(PendingActionKind.DECLARE_ATTACKERS) as PlayerAction.DeclareAttackers
            declaration.defenderByAttacker shouldBe mapOf(ForgeCardId(11) to Target.Player(ForgePlayerId(200)))
        }
    }) {
    companion object {
        private fun handles(
            attackOptions: Map<Int, Set<Int>> = mapOf(101 to setOf(0, 7), 102 to setOf(0)),
            maxAttackersByBlocker: Map<Int, Int> = emptyMap(),
            defaultDefender: ForgePlayerId? = ForgePlayerId(200),
        ) = RuntimeCombatWindow(
            attackerByInstanceId = mapOf(101 to ForgeCardId(11), 102 to ForgeCardId(12)),
            legalAlternativesByAttacker = attackOptions,
            blockerByInstanceId = mapOf(201 to ForgeCardId(21)),
            targetCardByInstanceId = mapOf(301 to ForgeCardId(31)),
            playerBySeatId = mapOf(1 to ForgePlayerId(100), 2 to ForgePlayerId(200)),
            defaultDefender = defaultDefender,
            maxAttackersByBlocker = maxAttackersByBlocker,
        )
    }
}

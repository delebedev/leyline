package leyline.mechanics.waterbend

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.game.codes.DetailKeys
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.ClientAccumulator
import leyline.testkit.FixturePinned
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.cancelActionReq
import leyline.testkit.detailInt
import leyline.testkit.effectCostResp
import leyline.testkit.gameStateMessages
import leyline.testkit.performAction
import leyline.testkit.persistentAnnotationsOfType
import leyline.tooling.headless.autoTapActionsResp
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ManaSpecType
import wotc.mtgo.gre.external.messaging.Messages.PayCostsReq

@FixturePinned
class WaterbendLifecycleTest :
    SessionTest({
        session(
            "Giant Koi pays activated Waterbend through PayCostsReq",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Giant Koi;Coral Merfolk;Grizzly Bears;Sol Ring;Island;Island;Island
                humanlibrary=Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val merfolkIid = human.battlefield.iid("Coral Merfolk")
            val bearIid = human.battlefield.iid("Grizzly Bears")
            val solRingIid = human.battlefield.iid("Sol Ring")
            val actions = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList
            val gsmActions =
                allMessages
                    .last { it.hasGameStateMessage() }
                    .gameStateMessage
                    .actionsList
                    .map { it.action }

            withClue(actions.map { "${it.actionType}:${it.abilityGrpId}:${it.grpId}" }) {
                actions.any { it.actionType == ActionType.Activate_add3 && it.abilityGrpId == 192601 } shouldBe true
            }
            withClue(gsmActions.map { "${it.actionType}:${it.abilityGrpId}:${it.manaCostList}" }) {
                gsmActions
                    .single { it.actionType == ActionType.Activate_add3 && it.abilityGrpId == 192601 }
                    .manaCostList
                    .single()
                    .count shouldBe 3
            }

            val prompt = after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()

            assertSoftly {
                allMessages.last { it.hasPrompt() }.prompt.promptId shouldBe PromptIds.PAY_COSTS
                assertWaterbendPaymentActions(
                    prompt,
                    ids = listOf(merfolkIid, bearIid, solRingIid),
                    creatureIds = setOf(merfolkIid, bearIid),
                )
            }

            val resolveSnap = messageSnapshot()
            respondToEffectCost(listOf(merfolkIid, bearIid, solRingIid))
            passUntilResolved(maxPasses = 8)

            val tappedIds =
                messagesSince(resolveSnap)
                    .flatMap { it.gameStateMessage.gameObjectsList }
                    .filter { it.isTapped }
                    .map { it.instanceId }
                    .toSet()

            assertSoftly {
                tappedIds shouldContain merfolkIid
                tappedIds shouldContain bearIid
                tappedIds shouldContain solRingIid
                bridge
                    .promptBridge(SeatId(1))
                    .journal
                    .activeConvokePayments() shouldBe emptyMap()
            }
        }

        session(
            "Ruinous Waterbending emits AdditionalCost CastingTimeOption when Waterbend is paid",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Ruinous Waterbending
                humanbattlefield=Swamp;Swamp;Swamp;Coral Merfolk;Grizzly Bears;Monastery Swiftspear;Sol Ring;Manalith
                humanlibrary=Swamp;Swamp;Swamp
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val merfolkIid = human.battlefield.iid("Coral Merfolk")
            val bearIid = human.battlefield.iid("Grizzly Bears")
            val solRingIid = human.battlefield.iid("Sol Ring")
            val manalithIid = human.battlefield.iid("Manalith")

            val cto = after { castSpellByName("Ruinous Waterbending").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            val waterbendOption =
                cto.castingTimeOptionReqList.single {
                    it.castingTimeOptionType == CastingTimeOptionType.AdditionalCost
                }
            waterbendOption.grpId shouldBe RUINOUS_WATERBEND_ABILITY_GRP_ID

            val payCosts = after { respondToOptionalCost(waterbendOption.ctoId) }.expectOnePayCostsReq()

            // protocol: Waterbend.payment-action
            assertSoftly {
                allMessages.last { it.hasPrompt() }.prompt.promptId shouldBe PromptIds.PAY_COSTS
                payCosts.manaCostList.any { it.count > 0 } shouldBe true
                assertWaterbendPaymentActions(
                    payCosts,
                    ids = listOf(merfolkIid, bearIid, solRingIid, manalithIid),
                    creatureIds = setOf(merfolkIid, bearIid),
                )
            }

            respondToEffectCost(listOf(merfolkIid, bearIid, solRingIid, manalithIid))
            passUntilResolved(maxPasses = 8)

            val additionalCostAnnotations =
                allMessages
                    .persistentAnnotationsOfType(AnnotationType.CastingTimeOption)
                    .filter { it.detailInt(DetailKeys.TYPE) == CastingTimeOptionType.AdditionalCost.number }

            // protocol: Waterbend.paid-option
            additionalCostAnnotations shouldHaveSize 1
            additionalCostAnnotations.single().detailInt(DetailKeys.ADDITIONAL_COST_GRP_ID) shouldBe RUINOUS_WATERBEND_ABILITY_GRP_ID

            val client = ClientAccumulator()
            allMessages.forEach(client::process)
            val stackIds = client.zones[ZoneIds.STACK]?.objectInstanceIdsList.orEmpty()
            val stackTrace =
                allMessages.gameStateMessages().mapNotNull { gsm ->
                    val zone = gsm.zonesList.firstOrNull { it.zoneId == ZoneIds.STACK }
                    val objects = gsm.gameObjectsList.filter { it.zoneId == ZoneIds.STACK }.map { it.instanceId }
                    if (zone == null && objects.isEmpty()) {
                        null
                    } else {
                        "gs=${gsm.gameStateId} zone=${zone?.objectInstanceIdsList} objects=$objects"
                    }
                }
            withClue("stack=$stackIds objects=${stackIds.map(client.objects::get)} trace=$stackTrace") {
                stackIds shouldBe emptyList()
            }
        }

        session(
            "Ruinous Waterbending accepts live Waterbend MakePayment responses",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Ruinous Waterbending
                humanbattlefield=Swamp;Swamp;Swamp;Coral Merfolk;Grizzly Bears;Sol Ring;Manalith
                humanlibrary=Swamp;Swamp;Swamp
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val merfolkIid = human.battlefield.iid("Coral Merfolk")
            val bearIid = human.battlefield.iid("Grizzly Bears")
            val solRingIid = human.battlefield.iid("Sol Ring")
            val manalithIid = human.battlefield.iid("Manalith")

            val cto = after { castSpellByName("Ruinous Waterbending").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            val waterbendOption =
                cto.castingTimeOptionReqList.single {
                    it.castingTimeOptionType == CastingTimeOptionType.AdditionalCost
                }
            after { respondToOptionalCost(waterbendOption.ctoId) }.expectOnePayCostsReq()

            val updatedPayCosts = after { respondToMakePayment(merfolkIid) }.expectOnePayCostsReq()
            assertSoftly {
                updatedPayCosts.manaCostList.single { it.colorList == listOf(ManaColor.Generic) }.count shouldBe 4
                updatedPayCosts.paymentActions.actionsList.any { it.instanceId == merfolkIid } shouldBe false
            }

            respondToMakePayment(bearIid)
            respondToMakePayment(solRingIid)
            respondToMakePayment(manalithIid)
            respondToPaymentDone()
            passUntilResolved(maxPasses = 8)

            assertSoftly {
                human.graveyard.iid("Ruinous Waterbending") shouldBeGreaterThan 0
                human.graveyard.iid("Coral Merfolk") shouldBeGreaterThan 0
                human.graveyard.iid("Grizzly Bears") shouldBeGreaterThan 0
                human.life shouldBe 22
                allMessages
                    .persistentAnnotationsOfType(AnnotationType.CastingTimeOption)
                    .filter { it.detailInt(DetailKeys.TYPE) == CastingTimeOptionType.AdditionalCost.number }
                    .shouldHaveSize(1)
            }
        }

        session(
            "Giant Koi's Waterbend is paid by the last helper without another request",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Giant Koi;Coral Merfolk;Sol Ring;Island;Island
                humanlibrary=Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val koiIid = human.battlefield.iid("Giant Koi")
            val merfolkIid = human.battlefield.iid("Coral Merfolk")
            val solRingIid = human.battlefield.iid("Sol Ring")

            after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
            respondToMakePayment(merfolkIid)
            respondToMakePayment(solRingIid)

            val resolveSnap = messageSnapshot()
            after { respondToMakePayment(koiIid) }.messages.none { it.hasPayCostsReq() }.shouldBeTrue()
            passUntilResolved(maxPasses = 8)

            val tappedIds =
                messagesSince(resolveSnap)
                    .flatMap { it.gameStateMessage.gameObjectsList }
                    .filter { it.isTapped }
                    .map { it.instanceId }
                    .toSet()

            tappedIds shouldContainExactlyInAnyOrder setOf(koiIid, merfolkIid, solRingIid)
        }

        fun board(
            hand: String,
            battlefield: String,
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$hand
            humanbattlefield=$battlefield
            humanlibrary=Island;Island;Island;Island;Island;Island;Island;Island;Island;Island
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        session(
            "Giant Koi can use Sol Ring as mana and cannot also tap it for Waterbend",
            puzzle = board("Plains", "Giant Koi;Coral Merfolk;Sol Ring"),
        ) {
            val ring = human.battlefield.iid("Sol Ring")

            fun useRingForMana(): PayCostsReq {
                val initial = after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
                val roles = initial.paymentActions.actionsList.filter { it.instanceId == ring }
                roles.map { it.actionType }.toSet() shouldBe setOf(ActionType.MakePayment, ActionType.ActivateMana)
                return after { respondToActivateMana(roles.single { it.actionType == ActionType.ActivateMana }) }.expectOnePayCostsReq()
            }
            val rest = useRingForMana()
            assertSoftly {
                rest.manaCostList.sumOf { it.count } shouldBe 1
                rest.paymentActions.actionsList.none { it.instanceId == ring } shouldBe true
                human.battlefield.card("Sol Ring").isTapped shouldBe true
            }
            val refused = after { respondToMakePayment(ring) }
            refused.expectOnePayCostsReq() shouldBe rest
            refused.messages.count { it.hasIllegalRequestMessage() } shouldBe 1
            cancelAction()
            human.battlefield.card("Sol Ring").isTapped shouldBe false

            useRingForMana()
            respondToMakePayment(human.battlefield.iid("Coral Merfolk"))
            passUntilResolved(maxPasses = 8)
            assertSoftly {
                human.battlefield.card("Sol Ring").isTapped shouldBe true
                human.battlefield.card("Coral Merfolk").isTapped shouldBe true
                human.battlefield.card("Giant Koi").isTapped shouldBe false
            }
        }

        session(
            "Waterbend auto-pay can use the mana ability of the permanent paying for its own ability",
            puzzle = board("Plains", "Giant Koi;Cryptolith Rite;Island;Island"),
        ) {
            val koi = human.battlefield.iid("Giant Koi")
            val payment = after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
            assertSoftly {
                payment.paymentActions.actionsList
                    .filter { it.instanceId == koi }
                    .map { it.actionType }
                    .toSet() shouldBe
                    setOf(ActionType.MakePayment, ActionType.ActivateMana)
                payment.autoTapActionsReq.autoTapSolutionsCount shouldBe 1
            }
            respondToAutoTap()
            human.battlefield.card("Giant Koi").isTapped shouldBe true
        }

        fun MatchFlowHarness.castWithWaterbend(spell: String): PayCostsReq {
            val offer = after { castSpellByName(spell).shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            val waterbend = offer.castingTimeOptionReqList.single { it.castingTimeOptionType == CastingTimeOptionType.AdditionalCost }
            return after { respondToOptionalCost(waterbend.ctoId) }.expectOnePayCostsReq()
        }

        fun MatchFlowHarness.tapped() =
            human
                .getZone(ZoneType.Battlefield)
                .cards
                .filter { it.isTapped }
                .map { it.name }

        listOf(
            WaterbendSpell(
                "Ruinous Waterbending",
                lands = listOf("Swamp", "Swamp", "Swamp"),
                helpers = listOf("Coral Merfolk", "Grizzly Bears", "Sol Ring", "Manalith"),
                extra = "Savannah Lions",
                rest = 3,
            ),
            WaterbendSpell(
                "Spirit Water Revival",
                lands = listOf("Island", "Island", "Island"),
                helpers = listOf("Coral Merfolk", "Grizzly Bears", "Sol Ring", "Manalith", "Ornithopter", "Memnite"),
                extra = "Savannah Lions",
                rest = 3,
            ),
        ).forEach { spell ->
            session(
                "${spell.name} offers no helper past its waterbend amount, can be taken back there, and lands pay the rest",
                puzzle = board(spell.name, (spell.lands + spell.helpers + spell.extra).joinToString(";")),
            ) {
                fun chooseEveryHelper(): PayCostsReq {
                    castWithWaterbend(spell.name)
                    return spell.helpers.map { after { respondToMakePayment(human.battlefield.iid(it)) }.expectOnePayCostsReq() }.last()
                }
                val lands =
                    human
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .filter { it.isLand }
                        .map { bridge.instanceId(it) }
                chooseEveryHelper()
                cancelAction()
                assertSoftly {
                    human.getZone(ZoneType.Hand).cards.map { it.name } shouldBe listOf(spell.name)
                    tapped().shouldBeEmpty()
                }

                val payment = chooseEveryHelper()
                assertSoftly {
                    payment.paymentActions.actionsList.none { it.actionType == ActionType.MakePayment } shouldBe true
                    payment.paymentActions.actionsList.map { it.instanceId } shouldContainAll lands
                    payment.autoTapActionsReq.autoTapSolutionsList
                        .single()
                        .autoTapActionsList
                        .map { it.instanceId } shouldContainExactlyInAnyOrder lands
                    payment.manaCostList.sumOf { it.count } shouldBe spell.rest
                }

                val again = after { respondToMakePayment(human.battlefield.iid(spell.extra)) }
                assertSoftly {
                    again.messages.count { it.hasIllegalRequestMessage() } shouldBe 1
                    again.expectOnePayCostsReq() shouldBe payment
                }

                respondToPaymentDone()
                passUntilResolved(maxPasses = 8)
                assertSoftly {
                    human.getZone(ZoneType.Hand).cards.none { it.name == spell.name } shouldBe true
                    // Ruinous Waterbending kills its own small helpers, so compare what is left untapped.
                    tapped() shouldContainAll spell.lands
                    human
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .filterNot { it.isTapped }
                        .map { it.name }
                        .minus(spell.extra)
                        .shouldBeEmpty()
                }
            }
        }

        session(
            "a refused payment reply is answered with the same payment and pays nothing",
            puzzle = board("Plains", "Giant Koi;Coral Merfolk;Sol Ring;Island;Island"),
        ) {
            after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
            val payment = after { respondToMakePayment(human.battlefield.iid("Sol Ring")) }.expectOnePayCostsReq()
            val merfolk = human.battlefield.iid("Coral Merfolk")
            val island = human.battlefield.iid("Island")

            fun pay(instanceId: Int) =
                performAction {
                    actionType = ActionType.MakePayment
                    this.instanceId = instanceId
                }

            listOf(
                "a card that cannot help" to pay(island),
                "a card already chosen" to pay(human.battlefield.iid("Sol Ring")),
                "no card" to pay(0),
                "a card named twice" to effectCostResp(listOf(merfolk, merfolk)),
                "a mana ability the payment does not offer" to
                    performAction {
                        actionType = ActionType.ActivateMana
                        instanceId = human.battlefield.iid("Sol Ring")
                    },
                "an action that is no payment" to performAction { actionType = ActionType.Cast },
                "a tap for an older state" to pay(merfolk).toBuilder().setGameStateId(1).build(),
                "Done for an older state" to performAction { actionType = ActionType.Pass }.toBuilder().setGameStateId(1).build(),
                "auto-pay for an older state" to autoTapActionsResp().toBuilder().setGameStateId(1).build(),
                "Cancel for an older state" to cancelActionReq().toBuilder().setGameStateId(1).build(),
            ).forEach { (what, reply) ->
                withClue(what) {
                    val before = messageSnapshot()
                    send(submitWithGsId(reply))
                    drainSink()
                    val answer = messagesSince(before)
                    answer.count { it.hasIllegalRequestMessage() } shouldBe 1
                    answer.single { it.hasPayCostsReq() }.payCostsReq shouldBe payment
                }
            }
            tapped().shouldBeEmpty()

            respondToMakePayment(merfolk)
            respondToPaymentDone()
            tapped() shouldContainExactlyInAnyOrder listOf("Coral Merfolk", "Sol Ring", "Island")
        }
    })

private data class WaterbendSpell(
    val name: String,
    val lands: List<String>,
    val helpers: List<String>,
    val extra: String,
    val rest: Int,
)

private fun assertWaterbendPaymentActions(
    payCosts: PayCostsReq,
    ids: List<Int>,
    creatureIds: Set<Int>,
) {
    val actions = payCosts.paymentActions.actionsList
    ids.forEach { iid ->
        val action = actions.single { it.instanceId == iid && it.actionType == ActionType.MakePayment }
        val mana =
            action.manaPaymentOptionsList
                .single()
                .manaList
                .single()
        assertSoftly {
            action.actionType shouldBe ActionType.MakePayment
            mana.abilityGrpId shouldBe 384
            mana.srcInstanceId shouldBe iid
            mana.specsList.map { it.type } shouldContain ManaSpecType.ManaSubstitution
            if (iid in creatureIds) {
                mana.specsList.map { it.type } shouldContain ManaSpecType.FromCreature
            }
        }
    }
}

private const val RUINOUS_WATERBEND_ABILITY_GRP_ID = 192688

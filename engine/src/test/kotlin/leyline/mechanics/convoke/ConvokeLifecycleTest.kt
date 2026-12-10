package leyline.mechanics.convoke

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.copilot.CopilotProposalService
import leyline.game.bundle.InvariantCheck
import leyline.game.bundle.InvariantSelection
import leyline.game.codes.DetailKeys
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.detailInt
import leyline.testkit.detailString
import leyline.testkit.hasDetail
import leyline.testkit.haveManaCost
import leyline.testkit.persistentAnnotationsOfType
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ManaSpecType
import wotc.mtgo.gre.external.messaging.Messages.PayCostsReq

class ConvokeLifecycleTest :
    SessionTest({
        session(
            "Convoke creature can satisfy colored mana for action affordability",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Conclave Tribunal
                humanbattlefield=Forest;Forest;Forest;Savannah Lions
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val tribunalHandIid = human.hand.iid("Conclave Tribunal")
            val actions =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq

            assertSoftly {
                actions.actionsList.any { it.actionType == ActionType.Cast && it.instanceId == tribunalHandIid } shouldBe true
                actions.inactiveActionsList.any { it.actionType == ActionType.Cast && it.instanceId == tribunalHandIid } shouldBe false
            }
        }

        session(
            "a mana creature whose mana the spell can spend convokes the symbol its mana can't pay",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Emmara, Voice of the Conclave
                humanbattlefield=Avacyn's Pilgrim;Plains;Plains
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            // Emmara costs {1}{G}{W}; the Pilgrim adds {W}, so only convoking it pays {G}
            val emmara = "Emmara, Voice of the Conclave"
            val pilgrimIid = human.battlefield.iid("Avacyn's Pilgrim")
            val emmaraIid = human.hand.iid(emmara)
            withClue("Emmara is offered to cast") {
                allMessages
                    .lastOrNull { it.hasActionsAvailableReq() }
                    ?.actionsAvailableReq
                    ?.actionsList
                    .orEmpty()
                    .any { it.actionType == ActionType.Cast && it.instanceId == emmaraIid } shouldBe true
            }

            val payCosts = after { castSpellByName(emmara).shouldBeTrue() }.expectOnePayCostsReq()
            payCosts.paymentActions.actionsList.map { it.instanceId } shouldContain pilgrimIid
            assertConvokePaymentActions(payCosts, listOf(pilgrimIid), ManaColor.Green_afc9)
            respondToMakePayment(pilgrimIid)
            respondToPaymentDone()
            passUntilResolved(maxPasses = 8)
            assertSoftly {
                human.battlefield.iid(emmara) shouldBeGreaterThan 0
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { !it.isTapped }
                    .map { it.name } shouldBe listOf(emmara)
            }
        }

        session(
            "a mana creature convokes only the coloured symbol it's needed for, so a two-mana source still taps for mana",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Root-Kin Ally
                humanbattlefield=Avacyn's Pilgrim;Palladium Myr;Forest;Plains;Plains
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            // Root-Kin Ally costs {4}{G}{G}: the Pilgrim convokes one {G}, the Forest pays the other, and the Myr's
            // {C}{C} and two Plains pay {4}. Convoking the Myr too would leave {3}{G} for three lands.
            val ally = "Root-Kin Ally"
            val pilgrimIid = human.battlefield.iid("Avacyn's Pilgrim")
            val allyIid = human.hand.iid(ally)
            withClue("Root-Kin Ally is offered to cast") {
                allMessages
                    .lastOrNull { it.hasActionsAvailableReq() }
                    ?.actionsAvailableReq
                    ?.actionsList
                    .orEmpty()
                    .any { it.actionType == ActionType.Cast && it.instanceId == allyIid } shouldBe true
            }

            val payCosts = after { castSpellByName(ally).shouldBeTrue() }.expectOnePayCostsReq()
            payCosts.paymentActions.actionsList.map { it.instanceId } shouldContain pilgrimIid
            respondToMakePayment(pilgrimIid)
            respondToPaymentDone()
            passUntilResolved(maxPasses = 8)
            assertSoftly {
                human.battlefield.iid(ally) shouldBeGreaterThan 0
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { !it.isTapped }
                    .map { it.name } shouldBe listOf(ally)
            }
        }

        session(
            "Conclave Tribunal accepts duplicate native Convoke source fields once",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Conclave Tribunal
                humanbattlefield=Plains;Plains;Plains;Coral Merfolk;Grizzly Bears
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val merfolkIid = human.battlefield.iid("Coral Merfolk")
            val bearIid = human.battlefield.iid("Grizzly Bears")
            val tribunalHandIid = human.hand.iid("Conclave Tribunal")
            val tribunalCastAction =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq
                    .actionsList
                    .single { it.actionType == ActionType.Cast && it.instanceId == tribunalHandIid }

            tribunalCastAction should haveManaCost(generic = 3, white = 1)

            val initialPayCosts = after { castSpellByName("Conclave Tribunal").shouldBeTrue() }.expectOnePayCostsReq()
            val tribunalForgeId = ForgeCardId(game().stackZone.first().id)
            val tribunalStackIid = bridge.getOrAllocInstanceId(tribunalForgeId).value
            assertSoftly {
                allMessages.last { it.hasPrompt() }.prompt.promptId shouldBe PromptIds.PAY_COSTS
                initialPayCosts.manaCostList.single { it.colorList == listOf(ManaColor.Generic) }.count shouldBe 3
                initialPayCosts.manaCostList.single { it.colorList == listOf(ManaColor.White_afc9) }.count shouldBe 1
                assertConvokePaymentActions(initialPayCosts, listOf(merfolkIid, bearIid))
            }

            val firstPaymentSnap = messageSnapshot()
            val updatedPayCosts = after { respondToMakePayment(merfolkIid, repeatInManaSelection = true) }.expectOnePayCostsReq()
            val interimConvokeCount =
                messagesSince(firstPaymentSnap).persistentAnnotationsOfType(AnnotationType.AbilityWordActive).filter {
                    it.detailString(DetailKeys.ABILITY_WORD_NAME) == "ConvokeCount"
                }
            assertSoftly {
                updatedPayCosts.manaCostList.single { it.colorList == listOf(ManaColor.Generic) }.count shouldBe 2
                updatedPayCosts.paymentActions.actionsList.any { it.instanceId == merfolkIid } shouldBe false
                updatedPayCosts.paymentActions.actionsList.single { it.instanceId == bearIid }
                interimConvokeCount.single().detailInt(DetailKeys.VALUE) shouldBe 1
                interimConvokeCount.single().affectorId shouldBe tribunalStackIid
            }

            val paymentSnap = messageSnapshot()
            respondToMakePayment(bearIid)
            respondToPaymentDone()

            val paymentAnnotations = annotationsSince(paymentSnap)
            val convokeManaPaid =
                paymentAnnotations.filter {
                    AnnotationType.ManaPaid in it.typeList &&
                        it.hasDetail(DetailKeys.SUBSTITUTION_GRPID) &&
                        it.detailInt(DetailKeys.SUBSTITUTION_GRPID) == KeywordAbilityIds.CONVOKE
                }
            val convokeCount =
                messagesSince(paymentSnap).persistentAnnotationsOfType(AnnotationType.AbilityWordActive).filter {
                    it.detailString(DetailKeys.ABILITY_WORD_NAME) == "ConvokeCount"
                }
            val convokeTappedIds =
                paymentAnnotations
                    .filter { AnnotationType.TappedUntappedPermanent in it.typeList }
                    .flatMap { it.affectedIdsList }
            val convokeLabel =
                paymentAnnotations.filter {
                    AnnotationType.AbilityWordActive in it.typeList &&
                        it.detailString(DetailKeys.ABILITY_WORD_NAME) == "Convoke"
                }
            assertSoftly {
                convokeManaPaid shouldHaveSize 2
                convokeManaPaid.map { it.affectorId }.toSet() shouldBe setOf(merfolkIid, bearIid)
                convokeManaPaid.forEach { it.hasDetail(DetailKeys.ID) shouldBe false }
                convokeTappedIds shouldContain merfolkIid
                convokeTappedIds shouldContain bearIid
                convokeCount.map { it.detailInt(DetailKeys.VALUE) } shouldContain 2
                convokeCount.last().detailInt(DetailKeys.ABILITY_GRP_ID_UPPER) shouldBe KeywordAbilityIds.CONVOKE
                convokeLabel shouldHaveSize 1
                convokeLabel.single().affectorId shouldBe human.battlefield.iid("Conclave Tribunal")
            }

            passUntilResolved(maxPasses = 8)
            human.battlefield.iid("Conclave Tribunal") shouldBeGreaterThan 0
            bridge
                .promptBridge(SeatId(1))
                .journal
                .activeConvokePayments(tribunalForgeId) shouldBe emptyList()
        }

        session(
            "white creature pays white Convoke pip through native MakePayment",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Conclave Tribunal
                humanbattlefield=Plains;Plains;Plains;Savannah Lions
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val lionIid = human.battlefield.iid("Savannah Lions")
            val initialPayCosts = after { castSpellByName("Conclave Tribunal").shouldBeTrue() }.expectOnePayCostsReq()
            val tribunalStackIid = bridge.instanceId(game().stackZone.first())
            assertConvokePaymentActions(initialPayCosts, listOf(lionIid), ManaColor.White_afc9)

            val firstPaymentSnap = messageSnapshot()
            val updatedPayCosts = after { respondToMakePayment(lionIid) }.expectOnePayCostsReq()
            val interimConvokeCount =
                messagesSince(firstPaymentSnap).persistentAnnotationsOfType(AnnotationType.AbilityWordActive).filter {
                    it.detailString(DetailKeys.ABILITY_WORD_NAME) == "ConvokeCount"
                }
            assertSoftly {
                updatedPayCosts.manaCostList.any { it.colorList == listOf(ManaColor.White_afc9) } shouldBe false
                updatedPayCosts.manaCostList.single { it.colorList == listOf(ManaColor.Generic) }.count shouldBe 3
                updatedPayCosts.paymentActions.actionsList.any { it.instanceId == lionIid } shouldBe false
                interimConvokeCount.single().affectorId shouldBe tribunalStackIid
            }

            val paymentSnap = messageSnapshot()
            respondToPaymentDone()
            val convokeManaPaid =
                annotationsSince(paymentSnap).filter {
                    AnnotationType.ManaPaid in it.typeList &&
                        it.hasDetail(DetailKeys.SUBSTITUTION_GRPID) &&
                        it.detailInt(DetailKeys.SUBSTITUTION_GRPID) == KeywordAbilityIds.CONVOKE
                }
            assertSoftly {
                convokeManaPaid.single().affectorId shouldBe lionIid
                convokeManaPaid.single().detailInt(DetailKeys.COLOR) shouldBe ManaColor.White_afc9.number
                convokeManaPaid.single().hasDetail(DetailKeys.ID) shouldBe false
            }

            passUntilResolved(maxPasses = 8)
            human.battlefield.iid("Conclave Tribunal") shouldBeGreaterThan 0
        }

        session(
            "selected white source keeps its frozen generic shard when its white peer is omitted",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Conclave Tribunal
                humanbattlefield=Plains;Plains;Plains;Savannah Lions;Savannah Lions
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val initialPayCosts = after { castSpellByName("Conclave Tribunal").shouldBeTrue() }.expectOnePayCostsReq()
            val genericWhiteSource =
                initialPayCosts.paymentActions.actionsList.single { action ->
                    action.manaPaymentOptionsList
                        .single()
                        .manaList
                        .single()
                        .color == ManaColor.Colorless_afc9
                }

            val paymentSnap = messageSnapshot()
            respondToMakePayment(genericWhiteSource.instanceId)
            respondToPaymentDone()

            val payment =
                annotationsSince(paymentSnap).single {
                    AnnotationType.ManaPaid in it.typeList &&
                        it.hasDetail(DetailKeys.SUBSTITUTION_GRPID) &&
                        it.detailInt(DetailKeys.SUBSTITUTION_GRPID) == KeywordAbilityIds.CONVOKE
                }
            assertSoftly {
                payment.affectorId shouldBe genericWhiteSource.instanceId
                payment.detailInt(DetailKeys.COLOR) shouldBe ManaColor.Colorless_afc9.number
            }
        }

        session(
            "declining all reducers does not mark the spell as convoked",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Conclave Tribunal
                humanbattlefield=Plains;Plains;Plains;Plains;Savannah Lions
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            after { castSpellByName("Conclave Tribunal").shouldBeTrue() }.expectOnePayCostsReq()
            val paymentSnap = messageSnapshot()
            respondToPaymentDone()
            passUntilResolved(maxPasses = 8)

            annotationsSince(paymentSnap)
                .filter { AnnotationType.AbilityWordActive in it.typeList }
                .filter { it.detailString(DetailKeys.ABILITY_WORD_NAME) == "Convoke" } shouldBe emptyList()
        }

        session(
            "Emmara is offered and paid when the green-white creature comes before the white one",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Emmara, Voice of the Conclave
                humanbattlefield=Wastes;Qasali Pridemage;Savannah Lions
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val emmaraIid = human.hand.iid("Emmara, Voice of the Conclave")
            val pridemageIid = human.battlefield.iid("Qasali Pridemage")
            val lionsIid = human.battlefield.iid("Savannah Lions")
            allMessages
                .last { it.hasActionsAvailableReq() }
                .actionsAvailableReq
                .actionsList
                .any { it.actionType == ActionType.Cast && it.instanceId == emmaraIid } shouldBe true

            val payCosts = after { castSpellByName("Emmara, Voice of the Conclave").shouldBeTrue() }.expectOnePayCostsReq()
            assertConvokePaymentActions(payCosts, listOf(pridemageIid), ManaColor.Green_afc9)
            assertConvokePaymentActions(payCosts, listOf(lionsIid), ManaColor.White_afc9)
            respondToMakePayment(pridemageIid)
            respondToMakePayment(lionsIid)
            respondToPaymentDone()
            passUntilResolved(maxPasses = 8)

            human.battlefield.iid("Emmara, Voice of the Conclave") shouldBeGreaterThan 0
        }

        session(
            "Hogaak's hybrid symbols are paid by black creatures through the Convoke prompt",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Hogaak, Arisen Necropolis
                humanbattlefield=Walking Corpse;Walking Corpse;Walking Corpse;Walking Corpse;Walking Corpse;Walking Corpse;Walking Corpse
                humanlibrary=Swamp;Swamp;Swamp
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val corpses = human.getZone(forge.game.zone.ZoneType.Battlefield).cards.map { bridge.instanceId(it) }
            val payCosts = after { castSpellByName("Hogaak, Arisen Necropolis").shouldBeTrue() }.expectOnePayCostsReq()
            assertSoftly {
                payCosts.manaCostList.single { it.colorList == listOf(ManaColor.Black_afc9, ManaColor.Green_afc9) }.count shouldBe 2
                payCosts.manaCostList.single { it.colorList == listOf(ManaColor.Generic) }.count shouldBe 5
            }
            corpses.forEach { respondToMakePayment(it) }
            respondToPaymentDone()
            passUntilResolved(maxPasses = 8)

            human.battlefield.iid("Hogaak, Arisen Necropolis") shouldBeGreaterThan 0
        }

        session(
            "Lands pay the rest of a convoked cost through their mana abilities",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Venerated Loxodon
                humanbattlefield=Forest;Forest;Emmara, Soul of the Accord;Llanowar Elves;Savannah Lions
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val creatures = listOf("Llanowar Elves", "Savannah Lions", "Emmara, Soul of the Accord").map { human.battlefield.iid(it) }
            val initial = after { castSpellByName("Venerated Loxodon").shouldBeTrue() }.expectOnePayCostsReq()
            val forests = initial.manaAbilityIds()
            assertSoftly {
                forests shouldHaveSize 2
                forests.forEach { withClue(it) { cardByIid(it).shouldNotBeNull().name shouldBe "Forest" } }
            }
            assertConvokePaymentActions(initial, creatures.take(2))

            creatures.dropLast(1).forEach { respondToMakePayment(it) }
            val rest = after { respondToMakePayment(creatures.last()) }.expectOnePayCostsReq()
            assertSoftly {
                rest.manaCostList.single().count shouldBe 2
                rest.manaAbilityIds() shouldContainExactlyInAnyOrder forests
                rest.autoTapActionsReq.autoTapSolutionsList
                    .single()
                    .autoTapActionsList
                    .map { it.instanceId } shouldContainExactlyInAnyOrder
                    forests
            }

            val last = after { respondToActivateMana(rest.manaAbility(forests.first())) }.expectOnePayCostsReq()
            last.manaCostList.single().count shouldBe 1
            respondToActivateMana(last.manaAbility(forests.last()))
            assertTapped(creatures + forests)
            passUntilResolved(maxPasses = 8)

            human.battlefield.iid("Venerated Loxodon") shouldBeGreaterThan 0
        }

        session(
            "Auto-pay finishes a convoked cost with the lands",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Venerated Loxodon
                humanbattlefield=Forest;Forest;Emmara, Soul of the Accord;Llanowar Elves;Savannah Lions
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val creatures = listOf("Llanowar Elves", "Savannah Lions", "Emmara, Soul of the Accord").map { human.battlefield.iid(it) }
            val forests = after { castSpellByName("Venerated Loxodon").shouldBeTrue() }.expectOnePayCostsReq().manaAbilityIds()
            forests shouldHaveSize 2
            creatures.forEach { respondToMakePayment(it) }
            respondToAutoTap()
            assertTapped(creatures + forests)
            passUntilResolved(maxPasses = 8)

            human.battlefield.iid("Venerated Loxodon") shouldBeGreaterThan 0
        }

        session(
            "Auto-pay after convoking two creatures pays the rest with the lands and the third creature",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Venerated Loxodon
                humanbattlefield=Forest;Forest;Emmara, Soul of the Accord;Llanowar Elves;Savannah Lions
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val (emmara, lions, elves) =
                listOf("Emmara, Soul of the Accord", "Savannah Lions", "Llanowar Elves").map { human.battlefield.iid(it) }
            val forests = after { castSpellByName("Venerated Loxodon").shouldBeTrue() }.expectOnePayCostsReq().manaAbilityIds()
            respondToMakePayment(emmara)
            val rest = after { respondToMakePayment(lions) }.expectOnePayCostsReq()
            assertSoftly {
                rest.manaCostList.single().count shouldBe 3
                // The plan names the Elves, still a convoke candidate, by its convoke payment as offered.
                val elvesOffer = rest.paymentActions.actionsList.single { it.instanceId == elves }
                elvesOffer.actionType shouldBe ActionType.MakePayment
                rest.autoTapActionsReq.autoTapSolutionsList
                    .single()
                    .autoTapActionsList
                    .map { it.instanceId to it.abilityGrpId } shouldContainExactlyInAnyOrder
                    forests.map { it to rest.manaAbility(it).abilityGrpId } + (elves to elvesOffer.abilityGrpId)
                rest.autoTapActionsReq.autoTapSolutionsList
                    .single()
                    .autoTapActionsList
                    .single { it.instanceId == elves }
                    .manaPaymentOption.manaList
                    .single()
                    .specsList
                    .map { it.type } shouldContainExactly listOf(ManaSpecType.Predictive, ManaSpecType.ManaSubstitution)
            }

            respondToAutoTap()
            assertTapped(listOf(emmara, lions, elves) + forests)
            passUntilResolved(maxPasses = 8)

            human.battlefield.iid("Venerated Loxodon") shouldBeGreaterThan 0
        }

        session(
            "No auto-pay plan when Forge's plan would tap a convoked creature",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Venerated Loxodon
                humanbattlefield=Forest;Emmara, Soul of the Accord;Llanowar Elves;Savannah Lions;Savannah Lions
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val creatures = listOf("Llanowar Elves", "Savannah Lions", "Emmara, Soul of the Accord").map { human.battlefield.iid(it) }
            after { castSpellByName("Venerated Loxodon").shouldBeTrue() }.expectOnePayCostsReq()
            creatures.dropLast(1).forEach { respondToMakePayment(it) }
            val rest = after { respondToMakePayment(creatures.last()) }.expectOnePayCostsReq()

            assertSoftly {
                rest.manaAbilityIds() shouldBe listOf(human.battlefield.iid("Forest"))
                rest.autoTapActionsReq.autoTapSolutionsList.shouldBeEmpty()
            }
        }

        // Siege Wurm still needs green and Venerated Loxodon white: whichever colour Forge would make by default,
        // one of the two casts needs the other.
        for (case in listOf(
            ColourCase("Siege Wurm", "Savannah Lions", 5, ManaColor.Green_afc9, ManaColor.Green_afc9),
            ColourCase("Venerated Loxodon", "Llanowar Elves", 3, ManaColor.White_afc9, ManaColor.Generic),
        )) {
            val spell = case.spell
            session(
                "A two-colour land pays the colour the player picks for $spell; sources with other costs are not offered",
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20

                    humanhand=$spell
                    humanbattlefield=Selesnya Guildgate;Forest;Ashnod's Altar;${List(case.count) { case.convoker }.joinToString(";")}
                    humanlibrary=Plains;Plains;Plains
                    ailibrary=Mountain;Mountain;Mountain
                    """.trimIndent(),
            ) {
                val guildgate = human.battlefield.iid("Selesnya Guildgate")
                val forest = human.battlefield.iid("Forest")
                val initial = after { castSpellByName(spell).shouldBeTrue() }.expectOnePayCostsReq()
                initial.manaAbilityIds() shouldContainExactlyInAnyOrder listOf(guildgate, forest)

                val creatures =
                    initial.paymentActions.actionsList
                        .filter { it.actionType == ActionType.MakePayment }
                        .map { it.instanceId }
                creatures shouldHaveSize case.count
                creatures.dropLast(1).forEach { respondToMakePayment(it) }
                val rest = after { respondToMakePayment(creatures.last()) }.expectOnePayCostsReq()
                val last = after { respondToActivateMana(rest.manaAbility(guildgate), case.color) }.expectOnePayCostsReq()
                last.manaCostList.single().let { it.count to it.colorList } shouldBe (1 to listOf(case.left))
                respondToActivateMana(last.manaAbility(forest))
                assertTapped(creatures + guildgate + forest)
                passUntilResolved(maxPasses = 8)

                human.battlefield.iid(spell) shouldBeGreaterThan 0
            }
        }

        session(
            "A plan on a source the payment does not offer is dropped, and the copilot pays with Done",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Venerated Loxodon
                humanbattlefield=Plains;Plains;Plains;Plains;T:c_a_treasure_sac;Savannah Lions
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            validation =
                InvariantSelection.protocolFactsExcept(
                    "#1323: a Treasure payment frame's ordering rules form a cycle",
                    InvariantCheck.AnnotationOrdering,
                ),
        ) {
            val treasure = bridge.instanceId(game().getCardsIn(ZoneType.Battlefield).single { it.name == "Treasure Token" })
            val payCosts = after { castSpellByName("Venerated Loxodon").shouldBeTrue() }.expectOnePayCostsReq()
            assertSoftly {
                // Forge plans {4}{W} with the four Plains and the Treasure, whose sacrifice the payment cannot ask about.
                payCosts.paymentActions.actionsList.none { it.instanceId == treasure } shouldBe true
                payCosts.autoTapActionsReq.autoTapSolutionsList.shouldBeEmpty()
            }

            val proposal = CopilotProposalService(bridge, SeatId(1)).propose(allMessages.last { it.hasPayCostsReq() })
            val response =
                ClientToGREMessage.parseFrom(
                    proposal.responses
                        .single()
                        .chunked(2)
                        .map { it.toInt(16).toByte() }
                        .toByteArray(),
                )
            response.performActionResp.actionsList
                .single()
                .actionType shouldBe ActionType.Pass

            respondToPaymentDone()
            passUntilResolved(maxPasses = 8)
            human.battlefield.iid("Venerated Loxodon") shouldBeGreaterThan 0
        }

        session(
            "No auto-pay plan when Forge taps a candidate for a colour its convoke payment does not pay",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Conclave Tribunal
                humanbattlefield=Forest;Forest;Birds of Paradise;Savannah Lions;Grizzly Bears
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val birds = human.battlefield.iid("Birds of Paradise")
            after { castSpellByName("Conclave Tribunal").shouldBeTrue() }.expectOnePayCostsReq()
            val rest = after { respondToMakePayment(human.battlefield.iid("Grizzly Bears")) }.expectOnePayCostsReq()
            assertSoftly {
                // Forge taps the Birds for {W}; as a convoke candidate the green Birds pays only generic.
                rest.paymentActions.actionsList
                    .single { it.instanceId == birds }
                    .manaPaymentOptionsList
                    .single()
                    .manaList
                    .single()
                    .color shouldBe ManaColor.Colorless_afc9
                rest.autoTapActionsReq.autoTapSolutionsList.shouldBeEmpty()
            }

            respondToPaymentDone()
            passUntilResolved(maxPasses = 8)
            human.battlefield.iid("Conclave Tribunal") shouldBeGreaterThan 0
        }
    })

private fun PayCostsReq.manaAbility(instanceId: Int) =
    paymentActions.actionsList.single { it.actionType == ActionType.ActivateMana && it.instanceId == instanceId }

/**
 * Asserts each card [iids] names is tapped. The one-turn puzzle game is over once the spell resolves, and
 * `cardByIid` finds no card of a player who has left the game, so this resolves through the human's battlefield.
 */
private fun MatchFlowHarness.assertTapped(iids: List<Int>) =
    assertSoftly {
        val battlefield = human.getCardsIn(ZoneType.Battlefield)
        iids.forEach { iid ->
            withClue(iid) {
                val forgeId = bridge.getForgeCardId(InstanceId(iid)).shouldNotBeNull()
                battlefield.singleOrNull { it.id == forgeId.value }.shouldNotBeNull().isTapped shouldBe true
            }
        }
    }

private fun PayCostsReq.manaAbilityIds(): List<Int> =
    paymentActions.actionsList.filter { it.actionType == ActionType.ActivateMana }.map { it.instanceId }

private fun assertConvokePaymentActions(
    payCosts: PayCostsReq,
    ids: List<Int>,
    expectedColor: ManaColor = ManaColor.Colorless_afc9,
) {
    val actions = payCosts.paymentActions.actionsList
    ids.forEach { iid ->
        val action = actions.single { it.instanceId == iid }
        val mana =
            action.manaPaymentOptionsList
                .single()
                .manaList
                .single()
        assertSoftly {
            action.actionType shouldBe ActionType.MakePayment
            action.abilityGrpId shouldBe KeywordAbilityIds.CONVOKE_PAYMENT
            mana.abilityGrpId shouldBe KeywordAbilityIds.CONVOKE_PAYMENT
            mana.srcInstanceId shouldBe iid
            mana.color shouldBe expectedColor
            mana.specsList.map { it.type } shouldContain ManaSpecType.FromCreature
            mana.specsList.map { it.type } shouldContain ManaSpecType.ManaSubstitution
        }
    }
}

/** A convoke cast whose last coloured symbol a two-colour land pays: [color] picked, [left] still owed after it. */
private data class ColourCase(
    val spell: String,
    val convoker: String,
    val count: Int,
    val color: ManaColor,
    val left: ManaColor,
)

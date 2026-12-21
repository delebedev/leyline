package leyline.bridge.coord

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.game.annotations.AnnotationOrderEnforcer
import leyline.game.codes.DetailKeys
import leyline.game.data.KeywordAbilityIds
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.battlefield
import leyline.testkit.detailInt
import leyline.testkit.effectCostResp
import leyline.testkit.graveyard
import leyline.testkit.hasDetail
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class CostPaymentCoordinatorTest :
    SessionTest({
        // protocol: ManaPaid.source-affector
        session(
            "automatic payment handles a mana source that sacrifices another creature",
            fullControl = true,
            puzzleFile = "data/puzzles/phyrexian-tower-sacrifice-mana.pzl",
        ) {
            val bridgedController = human.controller
            val orderLog = LoggerFactory.getLogger(AnnotationOrderEnforcer::class.java) as Logger
            val orderWarnings = ListAppender<ILoggingEvent>().apply { start() }
            orderLog.addAppender(orderWarnings)
            val resolved: Boolean
            try {
                castSpellByName("Bad Moon").shouldBeTrue()
                resolved =
                    passUntil(maxPasses = 8) {
                        runCatching { human.battlefield.card("Bad Moon") }.isSuccess
                    }
            } finally {
                orderLog.detachAppender(orderWarnings)
            }
            val bracketRows =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .map { it.gameStateMessage }
                    .last { gsm -> gsm.annotationsList.any { AnnotationType.ManaPaid in it.typeList } }
                    .annotationsList
                    .dropWhile { AnnotationType.AbilityInstanceCreated !in it.typeList }
            val manaAbility = bracketRows.first().affectedIdsList.single()
            val bracket = bracketRows.map { it.typeList.first() }
            assertSoftly {
                // The Tower's one activation makes {B}{B}: one bracket with two ManaPaid, and the frame orders without a cycle.
                orderWarnings.list
                    .filter { it.level == Level.WARN }
                    .map { it.formattedMessage }
                    .shouldBeEmpty()
                // protocol: Activate_Mana.bracket, Activate_Mana.cost-sacrifice
                bracket shouldBe
                    listOf(
                        AnnotationType.AbilityInstanceCreated,
                        AnnotationType.TappedUntappedPermanent,
                        AnnotationType.ObjectIdChanged,
                        AnnotationType.ZoneTransfer_af5a,
                        AnnotationType.UserActionTaken,
                        AnnotationType.ManaPaid,
                        AnnotationType.ManaPaid,
                        AnnotationType.AbilityInstanceDeleted,
                        AnnotationType.UserActionTaken,
                    )
                bracketRows
                    .filter { AnnotationType.ObjectIdChanged in it.typeList || AnnotationType.ZoneTransfer_af5a in it.typeList }
                    .map { it.affectorId } shouldBe listOf(manaAbility, manaAbility)
                human.controller shouldBe bridgedController
                resolved.shouldBeTrue()
                human.graveyard.card("Grizzly Bears").name shouldBe "Grizzly Bears"
                human.battlefield
                    .card("Phyrexian Tower")
                    .isTapped
                    .shouldBeTrue()
            }
        }

        session(
            "automatic payment sacrifices a mana creature to Phyrexian Tower before a valuable creature",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Bad Moon
                humanbattlefield=Phyrexian Tower;Llanowar Elves;Craterhoof Behemoth
                humanlibrary=Swamp;Swamp;Swamp
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            castSpellByName("Bad Moon").shouldBeTrue()
            passUntil(maxPasses = 8) { runCatching { human.battlefield.card("Bad Moon") }.isSuccess }
            assertSoftly {
                human.battlefield.card("Bad Moon").name shouldBe "Bad Moon"
                human.battlefield.card("Craterhoof Behemoth").name shouldBe "Craterhoof Behemoth"
            }
        }

        // protocol: Activate_Mana.cost-sacrifice
        session(
            "a source that also sacrifices itself keeps the other sacrifice's transfer rows",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Juggernaut
                humanbattlefield=Krark-Clan Ironworks;Ornithopter
                humanlibrary=Swamp;Swamp;Swamp
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            castSpellByName("Juggernaut").shouldBeTrue()
            passUntil(maxPasses = 8) { runCatching { human.battlefield.card("Juggernaut") }.isSuccess }
            val ornithopter = human.graveyard.iid("Ornithopter")
            // Ironworks pays with Ornithopter, then with itself: its own sacrifice claims the cast bracket.
            val rows = allMessages.filter { it.hasGameStateMessage() }.flatMap { it.gameStateMessage.annotationsList }
            assertSoftly {
                human.graveyard.card("Krark-Clan Ironworks").name shouldBe "Krark-Clan Ironworks"
                rows.filter { AnnotationType.ZoneTransfer_af5a in it.typeList }.map { it.affectedIdsList } shouldContain listOf(ornithopter)
            }
        }

        fun delvePuzzle(islands: Int = 5) =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=${List(islands) { "Island" }.joinToString(";")}
            humanhand=Treasure Cruise
            humangraveyard=Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest
            humanlibrary=Mountain;Mountain;Mountain;Mountain;Mountain
            ailibrary=Plains;Plains;Plains
            """.trimIndent()

        session("delve selects seven graveyard cards and pays only blue", puzzle = delvePuzzle()) {
            castSpellByName("Treasure Cruise").shouldBeTrue()
            val request = allMessages.last { it.hasPayCostsReq() }
            val selection = request.payCostsReq.effectCostReq.costSelection
            assertSoftly {
                selection.minSel shouldBe 0
                selection.maxSel shouldBe 7
                selection.idsList shouldHaveSize 9
                request.allowCancel shouldBe AllowCancel.Abort
            }
            val activePayment = checkNotNull(bridge.cutCoordinator.oneShotPayCosts.current())
            assertSoftly {
                bridge.cutCoordinator.acceptSettled(
                    effectCostResp(listOf(human.battlefield.iid("Island"))),
                    activePayment.gameStateId,
                ) shouldBe
                    false
                bridge.cutCoordinator.acceptSettled(effectCostResp(selection.idsList.take(8)), activePayment.gameStateId) shouldBe false
                bridge.cutCoordinator.acceptSettled(
                    effectCostResp(List(2) { selection.idsList.first() }),
                    activePayment.gameStateId,
                ) shouldBe
                    false
                bridge.cutCoordinator.oneShotPayCosts.current() shouldBe activePayment
            }
            val selected = selection.idsList.take(7)
            val paymentSnapshot = messageSnapshot()
            respondToEffectCost(selected)
            val paymentAnnotations =
                gameStateMessagesSince(paymentSnapshot)
                    .single { gsm ->
                        gsm.annotationsList.any {
                            it.hasDetail(DetailKeys.SUBSTITUTION_GRPID) &&
                                it.detailInt(DetailKeys.SUBSTITUTION_GRPID) == KeywordAbilityIds.DELVE
                        }
                    }.annotationsList
            val delvePayments =
                paymentAnnotations.filter {
                    AnnotationType.ManaPaid in it.typeList &&
                        it.hasDetail(DetailKeys.SUBSTITUTION_GRPID) &&
                        it.detailInt(DetailKeys.SUBSTITUTION_GRPID) == KeywordAbilityIds.DELVE
                }
            delvePayments.map { it.affectorId } shouldBe selected
            delvePayments.forEach {
                it.hasDetail(DetailKeys.ID) shouldBe false
                it.detailInt(DetailKeys.COLOR) shouldBe ManaColor.Generic.number
            }
            val spellIid = delvePayments.first().affectedIdsList.single()
            delvePayments.forEach { it.affectedIdsList shouldBe listOf(spellIid) }
            paymentAnnotations.indexOf(delvePayments.first()) shouldBe
                paymentAnnotations.indexOfLast { AnnotationType.ZoneTransfer_af5a in it.typeList } + 1
            passUntilResolved(maxPasses = 8)
            assertSoftly {
                human.getZone(ZoneType.Exile).size() shouldBe 7
                human.getZone(ZoneType.Graveyard).size() shouldBe 3
                human.getZone(ZoneType.Hand).size() shouldBe 3
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 1
                game().stackZone.isEmpty.shouldBeTrue()
            }
            playLand("Mountain").shouldBeTrue()
        }

        session("partial delve pays the remaining generic mana", puzzle = delvePuzzle()) {
            castSpellByName("Treasure Cruise").shouldBeTrue()
            val selection =
                allMessages
                    .last { it.hasPayCostsReq() }
                    .payCostsReq.effectCostReq.costSelection
            respondToEffectCost(selection.idsList.take(3))
            passUntilResolved(maxPasses = 8)
            assertSoftly {
                human.getZone(ZoneType.Exile).size() shouldBe 3
                human.getZone(ZoneType.Hand).size() shouldBe 3
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 5
            }
        }

        session("zero delve can pay the full mana cost", puzzle = delvePuzzle(8)) {
            castSpellByName("Treasure Cruise").shouldBeTrue()
            respondToEffectCost(emptyList())
            passUntilResolved(maxPasses = 8)
            assertSoftly {
                human.getZone(ZoneType.Exile).size() shouldBe 0
                human.getZone(ZoneType.Hand).size() shouldBe 3
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 8
            }
        }

        session("cancelling delve abandons even a fully affordable cast", puzzle = delvePuzzle(8)) {
            castSpellByName("Treasure Cruise").shouldBeTrue()
            val paymentCount = allMessages.count { it.hasPayCostsReq() }
            val cancel = after { cancelAction() }
            assertSoftly {
                cancel.messages.any { it.hasActionsAvailableReq() }.shouldBeTrue()
                human.hand.card("Treasure Cruise").name shouldBe "Treasure Cruise"
                human.getZone(ZoneType.Exile).size() shouldBe 0
                human.getZone(ZoneType.Graveyard).size() shouldBe 9
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
                game().stackZone.isEmpty.shouldBeTrue()
                allMessages.count { it.hasPayCostsReq() } shouldBe paymentCount
            }
            castSpellByName("Treasure Cruise").shouldBeTrue()
            respondToEffectCost(emptyList())
            passUntilResolved(maxPasses = 8)
            human.getZone(ZoneType.Hand).size() shouldBe 3
        }
        session(
            "cancelling delve stops before convoke and restores priority",
            puzzle =
                delvePuzzle(0)
                    .replace("humanbattlefield=", "humanbattlefield=" + List(7) { "Walking Corpse" }.joinToString(";"))
                    .replace("humanhand=Treasure Cruise", "humanhand=Hogaak, Arisen Necropolis"),
        ) {
            castSpellByName("Hogaak, Arisen Necropolis").shouldBeTrue()
            val paymentCount = allMessages.count { it.hasPayCostsReq() }
            val cancel = after { cancelAction() }
            assertSoftly {
                cancel.messages.any { it.hasActionsAvailableReq() }.shouldBeTrue()
                allMessages.count { it.hasPayCostsReq() } shouldBe paymentCount
                human.hand.card("Hogaak, Arisen Necropolis").name shouldBe "Hogaak, Arisen Necropolis"
                human.getZone(ZoneType.Exile).size() shouldBe 0
                human.getZone(ZoneType.Graveyard).size() shouldBe 9
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
                game().stackZone.isEmpty.shouldBeTrue()
            }
        }

        session("insufficient mana rolls back zero delve without exiling", puzzle = delvePuzzle()) {
            castSpellByName("Treasure Cruise").shouldBeTrue()
            respondToEffectCost(emptyList())
            assertSoftly {
                human.hand.card("Treasure Cruise").name shouldBe "Treasure Cruise"
                human.getZone(ZoneType.Exile).size() shouldBe 0
                human.getZone(ZoneType.Graveyard).size() shouldBe 9
                game().stackZone.isEmpty.shouldBeTrue()
            }
        }

        session(
            "Dig Through Time delves six and retains both blue costs",
            puzzle = delvePuzzle(2).replace("Treasure Cruise", "Dig Through Time"),
        ) {
            castSpellByName("Dig Through Time").shouldBeTrue()
            val selection =
                allMessages
                    .last { it.hasPayCostsReq() }
                    .payCostsReq.effectCostReq.costSelection
            selection.maxSel shouldBe 6
            respondToEffectCost(selection.idsList.take(6))
            assertSoftly {
                human.getZone(ZoneType.Exile).size() shouldBe 6
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 2
                game().stackZone.single().name shouldBe "Dig Through Time"
            }
        }
        // protocol: ManaPaid.color-value
        session(
            "a Swamp paying a black-red hybrid cost pays black",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Swamp
                humanhand=Rakdos Cackler
                humanlibrary=Swamp;Swamp;Swamp
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            castSpellByName("Rakdos Cackler").shouldBeTrue()
            allMessages
                .filter { it.hasGameStateMessage() }
                .flatMap { it.gameStateMessage.annotationsList }
                .single { AnnotationType.ManaPaid in it.typeList }
                .detailInt(DetailKeys.COLOR) shouldBe ManaColor.Black_afc9.number
        }
    })

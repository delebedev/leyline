package leyline.mechanics.life

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.acceptance.AcceptancePaths
import leyline.game.codes.DetailKeys
import leyline.testkit.ProtocolContract
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/** Life paid as a cost names the spell or ability it paid for (ModifiedLife.affector). */
class PayLifeCostAffectorTest :
    SessionTest({
        fun List<AnnotationInfo>.castSpell(): AnnotationInfo =
            single { a -> AnnotationType.ZoneTransfer_af5a in a.typeList && a.detailsList.any { "CastSpell" in it.valueStringList } }

        /** Life paid toward a spell comes at or after its CastSpell transfer, cued and naming the spell. */
        fun assertPaidForSpell(
            gsms: List<GameStateMessage>,
            life: Int,
        ) {
            val paidIn = gsms.indexOfFirst { g -> g.annotationsList.any { AnnotationType.ModifiedLife in it.typeList } }
            val rows = gsms[paidIn].annotationsList
            val paid = rows.indexOfFirst { AnnotationType.ModifiedLife in it.typeList }
            val cast = gsms.flatMap { it.annotationsList }.castSpell()
            val castIn = gsms.indexOfFirst { cast in it.annotationsList }
            withClue("annotations=$rows") {
                assertSoftly {
                    rows[paid].detailInt(DetailKeys.LIFE) shouldBe life
                    rows[paid].affectorId shouldBe cast.affectedIdsList.single()
                    rows[paid - 1].typeList shouldContain AnnotationType.SyntheticEvent
                    rows[paid - 1].affectorId shouldBe rows[paid].affectorId
                    castIn shouldBeLessThanOrEqual paidIn
                }
            }
        }

        // protocol: ModifiedLife.affector, SyntheticEvent.precedes-life-loss, TappedUntappedPermanent.activation-cost-affector
        session(
            "life paid to activate an ability names that ability",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Tavern Swindler
                humanlibrary=Swamp;Swamp;Swamp
                ailibrary=Mountain;Mountain;Mountain
                """,
        ) {
            val before = messageSnapshot()
            activateAbility("Tavern Swindler").shouldBe(true)

            val gsm =
                messagesSince(before)
                    .filter { it.hasGameStateMessage() }
                    .map { it.gameStateMessage }
                    .first { g -> g.annotationsList.any { AnnotationType.ModifiedLife in it.typeList } }
            val life = gsm.annotationsList.single { AnnotationType.ModifiedLife in it.typeList }
            val created = gsm.annotationsList.single { AnnotationType.AbilityInstanceCreated in it.typeList }
            val types = gsm.annotationsList.map { it.typeList.first() }
            val synthetic = gsm.annotationsList.single { AnnotationType.SyntheticEvent in it.typeList }
            val tapped = gsm.annotationsList.single { AnnotationType.TappedUntappedPermanent in it.typeList }
            withClue("annotations=${gsm.annotationsList}") {
                assertSoftly {
                    tapped.affectorId shouldBe created.affectedIdsList.single()
                    tapped.affectedIdsList shouldBe listOf(created.affectorId)
                    life.detailInt(DetailKeys.LIFE) shouldBe -3
                    life.affectorId shouldBe created.affectedIdsList.single()
                    synthetic.affectorId shouldBe life.affectorId
                    types.indexOf(AnnotationType.SyntheticEvent) + 1 shouldBe types.indexOf(AnnotationType.ModifiedLife)
                }
            }
            ProtocolContract.load(AcceptancePaths.resolve("conformance/contracts/tavern-swindler-pay-life.yaml")).verify(allMessages)
        }

        // protocol: ModifiedLife.affector
        session(
            "life paid for a Phyrexian mana symbol names the spell on the stack",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Dismember
                humanbattlefield=Swamp;Swamp
                humanlibrary=Swamp;Swamp
                aibattlefield=Grizzly Bears
                ailibrary=Forest;Forest
                """,
        ) {
            val before = messageSnapshot()
            val request = after { castSpellByName("Dismember") shouldBe true }.expectOneCastingTimeOptionsReq()
            val rows = request.castingTimeOptionReqList.map { it.ctoId }
            respondToManaTypeChoices(listOf(rows[0] to ManaColor.Phyrexian_afc9, rows[1] to ManaColor.Black_afc9))
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))

            assertPaidForSpell(messagesSince(before).filter { it.hasGameStateMessage() }.map { it.gameStateMessage }, -2)
        }

        // protocol: ModifiedLife.affector, SyntheticEvent.precedes-life-loss
        session(
            "life paid to a mana ability names that mana ability inside its bracket",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Raging Goblin
                humanbattlefield=Sunbaked Canyon
                humanlibrary=Swamp;Swamp
                ailibrary=Forest;Forest
                """,
        ) {
            val before = messageSnapshot()
            castSpellByName("Raging Goblin") shouldBe true

            val gsm =
                messagesSince(before)
                    .filter { it.hasGameStateMessage() }
                    .map { it.gameStateMessage }
                    .first { g -> g.annotationsList.any { AnnotationType.ModifiedLife in it.typeList } }
            val types = gsm.annotationsList.map { it.typeList.first() }
            val life = gsm.annotationsList.single { AnnotationType.ModifiedLife in it.typeList }
            val manaAbility =
                gsm.annotationsList
                    .single { AnnotationType.AbilityInstanceCreated in it.typeList }
                    .affectedIdsList
                    .single()
            withClue("annotations=${gsm.annotationsList}") {
                assertSoftly {
                    life.detailInt(DetailKeys.LIFE) shouldBe -1
                    life.affectorId shouldBe manaAbility
                    types.indexOf(AnnotationType.SyntheticEvent) + 1 shouldBe types.indexOf(AnnotationType.ModifiedLife)
                    types.indexOf(AnnotationType.ModifiedLife) shouldBeLessThan types.indexOf(AnnotationType.AbilityInstanceDeleted)
                }
            }
        }

        // protocol: ModifiedLife.affector, SyntheticEvent.precedes-life-loss
        session(
            "life chosen as an additional cost names the spell on the stack",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Bitter Triumph;Grizzly Bears
                humanbattlefield=Swamp;Swamp
                humanlibrary=Island;Island;Island
                aibattlefield=Centaur Courser
                ailibrary=Island;Island;Island
                """,
        ) {
            val before = messageSnapshot()
            val option =
                after { castSpellByName("Bitter Triumph") }
                    .expectOneCastingTimeOptionsReq()
                    .castingTimeOptionReqList
                    .single()
            respondToAlternateCost(option.ctoId, option.selectNReq.idsList[0])
            selectTargets(listOf(ai.battlefield.iid("Centaur Courser")))

            assertPaidForSpell(messagesSince(before).filter { it.hasGameStateMessage() }.map { it.gameStateMessage }, -3)
        }

        // protocol: ModifiedLife.affector
        session(
            "life paid before a later cost prompt names the paying permanent",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Warren Soultrader;Grizzly Bears;Llanowar Elves
                humanlibrary=Swamp;Swamp
                ailibrary=Forest;Forest
                """,
        ) {
            val before = messageSnapshot()
            activateAbility("Warren Soultrader") shouldBe true
            val life =
                messagesSince(before)
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.annotationsList }
                    .single { AnnotationType.ModifiedLife in it.typeList }
            val sacrifice =
                messagesSince(before)
                    .last { it.hasPayCostsReq() }
                    .payCostsReq.effectCostReq.costSelection
            respondToEffectCost(listOf(sacrifice.idsList.first()))
            withClue("life=$life") {
                assertSoftly {
                    life.detailInt(DetailKeys.LIFE) shouldBe -1
                    life.affectorId shouldBe human.battlefield.iid("Warren Soultrader")
                }
            }
        }

        // protocol: ModifiedLife.affector
        session(
            "life gained from a mana ability while a spell is paid is not a paid loss",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Signal Pest
                humanbattlefield=Pristine Talisman
                humanlibrary=Swamp;Swamp
                ailibrary=Forest;Forest
                """,
        ) {
            val before = messageSnapshot()
            castSpellByName("Signal Pest") shouldBe true

            val annotations =
                messagesSince(before)
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.annotationsList }
            val gain = annotations.single { AnnotationType.ModifiedLife in it.typeList }
            withClue("annotations=$annotations") {
                assertSoftly {
                    gain.detailInt(DetailKeys.LIFE) shouldBe 1
                    gain.affectorId shouldNotBe annotations.castSpell().affectedIdsList.single()
                    annotations.none { AnnotationType.SyntheticEvent in it.typeList } shouldBe true
                }
            }
        }
    })

package leyline.mechanics.life

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/** Life paid as a cost names the spell or ability it paid for (ModifiedLife.affector). */
class PayLifeCostAffectorTest :
    SessionTest({
        fun List<AnnotationInfo>.castSpell(): AnnotationInfo =
            single { a -> AnnotationType.ZoneTransfer_af5a in a.typeList && a.detailsList.any { "CastSpell" in it.valueStringList } }

        // protocol: ModifiedLife.affector, SyntheticEvent.precedes-life-loss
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
            withClue("annotations=${gsm.annotationsList}") {
                assertSoftly {
                    life.detailInt(DetailKeys.LIFE) shouldBe -3
                    life.affectorId shouldBe created.affectedIdsList.single()
                    synthetic.affectorId shouldBe life.affectorId
                    types.indexOf(AnnotationType.SyntheticEvent) + 1 shouldBe types.indexOf(AnnotationType.ModifiedLife)
                }
            }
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

            val annotations: List<AnnotationInfo> =
                messagesSince(before)
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.annotationsList }
            val life = annotations.single { AnnotationType.ModifiedLife in it.typeList }
            val cast = annotations.castSpell()
            withClue("annotations=$annotations") {
                assertSoftly {
                    life.detailInt(DetailKeys.LIFE) shouldBe -2
                    life.affectorId shouldBe cast.affectedIdsList.single()
                }
            }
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

        // protocol: ModifiedLife.affector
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

            val annotations =
                messagesSince(before)
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.annotationsList }
            val life = annotations.first { AnnotationType.ModifiedLife in it.typeList }
            val cast = annotations.castSpell()
            withClue("annotations=$annotations") {
                assertSoftly {
                    life.detailInt(DetailKeys.LIFE) shouldBe -3
                    life.affectorId shouldBe cast.affectedIdsList.single()
                }
            }
        }
    })

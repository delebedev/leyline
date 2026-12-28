package leyline.session.actions

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.detailString
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/**
 * An activation that sacrifices its own source taps it and spends mana first, and links the
 * ability to the instance that was sacrificed. A targeted ability is announced before its
 * costs are paid. A token leaves no graveyard card, and a
 * replacement effect can exile the source instead.
 */
class SourceSacrificeCostTest :
    SessionTest({
        data class Case(
            val source: String,
            val battlefield: String,
            val taps: Boolean,
            val mana: Int,
            val destination: Int = ZoneIds.P1_GRAVEYARD,
            val category: String = "Sacrifice",
        )

        for (case in listOf(
            Case("Food Token", "T:c_a_food_sac;Swamp;Swamp", taps = true, mana = 2),
            Case("Food Token", "T:c_a_food_sac;Swamp;Swamp;Rest in Peace", taps = true, mana = 2),
            Case("Clue Token", "T:c_a_clue_draw;Swamp;Swamp", taps = false, mana = 2),
            Case("Aether Spellbomb", "Aether Spellbomb;Island", taps = false, mana = 1),
            Case("Mogg Fanatic", "Mogg Fanatic", taps = false, mana = 0),
            Case("Evolving Wilds", "Evolving Wilds;Rest in Peace", taps = true, mana = 0, ZoneIds.EXILE, "Exile"),
            Case("Fountainport Bell", "Fountainport Bell;Swamp;Rest in Peace", taps = false, mana = 1, ZoneIds.EXILE, "Exile"),
        )) {
            session(
                "${case.battlefield} pays its costs before ${case.source} leaves as ${case.category}",
                forgeCatalog = true,
                puzzle = """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=${case.battlefield}
                    humanlibrary=Forest;Forest;Forest
                    aibattlefield=Runeclaw Bear
                    ailibrary=Mountain;Mountain;Mountain
                """,
            ) {
                val source = human.battlefield.iid(case.source)
                val start = messageSnapshot()
                activateAbility(case.source).shouldBeTrue()
                if (messagesSince(start).any { it.hasSelectTargetsReq() }) selectTargets(listOf(ai.battlefield.iid("Runeclaw Bear")))

                val frame =
                    messagesSince(start).gameStateMessages().first { state ->
                        state.annotationsList.any {
                            AnnotationType.ObjectIdChanged in it.typeList &&
                                it.detailInt(DetailKeys.ORIG_ID) == source
                        }
                    }
                val rows = frame.annotationsList
                val ability =
                    messagesSince(start)
                        .gameStateMessages()
                        .flatMap { it.annotationsList }
                        .first { AnnotationType.AbilityInstanceCreated in it.typeList && it.affectorId == source }
                        .affectedIdsList
                        .single()
                val renamed =
                    rows.single { AnnotationType.ObjectIdChanged in it.typeList && it.detailInt(DetailKeys.ORIG_ID) == source }
                val moved =
                    rows.single {
                        AnnotationType.ZoneTransfer_af5a in it.typeList &&
                            renamed.detailInt(DetailKeys.NEW_ID) in it.affectedIdsList
                    }
                val sourceTaps = rows.filter { AnnotationType.TappedUntappedPermanent in it.typeList && it.affectorId == ability }
                val payments = rows.filter { AnnotationType.ManaPaid in it.typeList && ability in it.affectedIdsList }
                val links = frame.persistentAnnotationsList.filter { AnnotationType.LinkInfo in it.typeList }
                assertSoftly {
                    renamed.affectorId shouldBe ability
                    moved.affectorId shouldBe ability
                    moved.detailString(DetailKeys.CATEGORY) shouldBe case.category
                    moved.detailInt(DetailKeys.ZONE_DEST) shouldBe case.destination
                    sourceTaps.map { it.affectedIdsList } shouldBe if (case.taps) listOf(listOf(source)) else emptyList()
                    payments.size shouldBe case.mana
                    (sourceTaps + payments).filter { rows.indexOf(it) > rows.indexOf(renamed) } shouldBe emptyList()
                    links.map {
                        Triple(
                            it.affectorId,
                            it.affectedIdsList.toList(),
                            it.detailInt(DetailKeys.LINK_TYPE),
                        )
                    } shouldContainExactly
                        listOf(Triple(ability, listOf(source), 2))
                }
            }
        }
    })

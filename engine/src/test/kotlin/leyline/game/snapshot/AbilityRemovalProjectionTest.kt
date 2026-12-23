package leyline.game.snapshot

import forge.game.ability.AbilityKey
import forge.game.card.Card
import forge.game.card.CounterEnumType
import forge.game.card.CounterType
import forge.game.combat.CombatUtil
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import leyline.bridge.types.ForgeCardId
import leyline.game.codes.DetailKeys
import leyline.game.data.KeywordAbilityIds
import leyline.testkit.Board
import leyline.testkit.BoardTest
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

class AbilityRemovalProjectionTest :
    BoardTest({
        test("a slime counter removes every printed ability with RemoveAbility all and Sludge leaving restores them") {
            val board = startPuzzleAtMain1(SLUDGE_PUZZLE)
            board.gameStart()
            val serra = board.human.battlefield.card("Serra Angel")
            val sludge = board.human.battlefield.card("Sludge Monster")
            val sentry = board.human.battlefield.card("Steadfast Sentry")
            val serraRows = board.printedRows(serra)
            val sentryRows = board.printedRows(sentry)

            val removed = board.snapshotDiff(checkSba = true) { serra.addSlimeCounter(board) }
            val row = removed.persistentAnnotationsList.single { AnnotationType.RemoveAbility in it.typeList }
            val effectId = row.detailInt("effect_id")
            assertSoftly {
                serra.hasKeyword("Flying") shouldBe false
                serra.hasKeyword("Vigilance") shouldBe false
                serraRows.size shouldBe 2
                removed.objectFor(board, serra).uniqueAbilitiesList.map { it.grpId } shouldBe emptyList()
                row.typeList shouldBe listOf(AnnotationType.RemoveAbility, AnnotationType.LayeredEffect)
                row.affectedIdsList shouldBe listOf(board.iid(serra))
                row.affectorId shouldBe board.iid(sludge)
                row.detailsList.map { it.key } shouldBe listOf(board.iid(serra).toString(), "effect_id")
                row.detailsList.first().valueStringList shouldBe listOf("all")
                removed.annotationsList.created(effectId) shouldBe 1
                board.projected(sentry).uniqueAbilitiesList.map { it.grpId } shouldBe sentryRows
            }

            val restored = board.snapshotDiff(checkSba = true) { destroy(sludge, board.game) }
            assertSoftly {
                serra.hasKeyword("Flying") shouldBe true
                restored.objectFor(board, serra).uniqueAbilitiesList.map { it.grpId } shouldBe serraRows
                restored.annotationsList.destroyed(effectId) shouldBe 1
                restored.diffDeletedPersistentAnnotationIdsList shouldContain row.id
                restored.persistentAnnotationsList.none { AnnotationType.RemoveAbility in it.typeList } shouldBe true
                board.projected(sentry).uniqueAbilitiesList.map { it.grpId } shouldBe sentryRows
            }
        }

        test("an ability granted after the removal survives while printed rows stay removed") {
            val board = startPuzzleAtMain1(SLUDGE_PUZZLE)
            board.gameStart()
            val serra = board.human.battlefield.card("Serra Angel")
            board.snapshotDiff(checkSba = true) { serra.addSlimeCounter(board) }

            board.snapshotDiff(checkSba = true) {
                serra.addCounterInternal(CounterType.getType("Flying"), 1, board.human, true, null, AbilityKey.newMap())
            }
            val rows = board.projected(serra).uniqueAbilitiesList.map { it.grpId }
            assertSoftly {
                serra.hasKeyword("Flying") shouldBe true
                serra.hasKeyword("Vigilance") shouldBe false
                rows shouldBe listOf(FLYING_GRP_ID)
            }
        }

        test("a face-down permanent that loses all abilities shows neither its earlier grants nor its face-down ward") {
            val board = startPuzzleAtMain1(FACE_DOWN_SLUDGE_PUZZLE)
            board.gameStart()
            val serra = board.human.battlefield.card("Serra Angel")
            val gond = board.human.battlefield.card("Presence of Gond")
            serra.turnFaceDown() shouldBe true
            serra.setCloaked(gond.spellAbilities.first())
            board.snapshotDiff(checkSba = true) {
                serra.addCounterInternal(CounterType.getType("Flying"), 1, board.human, true, null, AbilityKey.newMap())
            }
            board.projected(serra).uniqueAbilitiesList.map { it.grpId } shouldContainAll
                listOf(KeywordAbilityIds.WARD_TWO, FLYING_GRP_ID, PRESENCE_OF_GOND_GRANT_ROW)

            val removed =
                board.snapshotDiff(checkSba = true) {
                    board.game.action.moveToPlay(board.human.hand.card("Sludge Monster"), null, AbilityKey.newMap())
                    serra.addSlimeCounter(board)
                }
            val obj = removed.objectFor(board, serra)
            val row = removed.persistentAnnotationsList.single { AnnotationType.RemoveAbility in it.typeList }
            assertSoftly {
                serra.hasKeyword("Flying") shouldBe false
                obj.isFacedown shouldBe true
                obj.uniqueAbilitiesList.map { it.grpId } shouldBe emptyList()
                row.affectedIdsList shouldBe listOf(board.iid(serra))
                row.detailsList.first().valueStringList shouldBe listOf("all")
            }
        }

        test("a face-down permanent that loses one keyword publishes no row naming the hidden card's abilities") {
            val board = startPuzzleAtMain1(FACE_DOWN_TETHER_PUZZLE)
            board.gameStart()
            val serra = board.human.battlefield.card("Serra Angel")
            serra.turnFaceDown() shouldBe true
            serra.setCloaked(
                board.human.battlefield
                    .card("Sky Tether")
                    .spellAbilities
                    .first(),
            )
            val gsm = board.snapshotDiff(checkSba = true) {}
            val full = board.bridge.viewerProjectionCursor().fullState!!
            assertSoftly {
                serra.hasKeyword("Flying") shouldBe false
                board.projected(serra).isFacedown shouldBe true
                board.projected(serra).uniqueAbilitiesList.map { it.grpId } shouldNotContain FLYING_GRP_ID
                (gsm.persistentAnnotationsList + full.persistentAnnotationsList)
                    .none { AnnotationType.RemoveAbility in it.typeList && board.iid(serra) in it.affectedIdsList } shouldBe true
            }
        }

        test("losing one keyword removes only that row with the grpId list and can't-have hides any grant") {
            val board =
                startPuzzleAtMain1(
                    ARCHETYPE_PUZZLE.replace(
                        "aibattlefield=Atraxa, Praetors' Voice",
                        "aibattlefield=Atraxa, Praetors' Voice;Levitation",
                    ),
                )
            board.gameStart()
            val atraxa = board.ai.battlefield.card("Atraxa, Praetors' Voice")
            val hawk = board.human.battlefield.card("Healer's Hawk")
            val archetype = board.human.battlefield.card("Archetype of Imagination")
            val atraxaRows = board.printedRows(atraxa)
            val flyingRow =
                atraxaRows.single {
                    board.bridge.cardRepository
                        .findAbilityLocalization(it)
                        ?.keyword == "Flying"
                }
            val row =
                board.bridge
                    .viewerProjectionCursor()
                    .fullState!!
                    .persistentAnnotationsList
                    .single { AnnotationType.RemoveAbility in it.typeList && board.iid(atraxa) in it.affectedIdsList }
            assertSoftly {
                atraxa.hasKeyword("Flying") shouldBe false
                board.projected(atraxa).uniqueAbilitiesList.map { it.grpId } shouldBe atraxaRows - flyingRow
                row.detailsList.first().valueInt32List shouldBe listOf(flyingRow)
                row.affectorId shouldBe board.iid(archetype)
                board.projected(hawk).uniqueAbilitiesList.map { it.grpId } shouldContain FLYING_GRP_ID
            }

            val restored = board.snapshotDiff(checkSba = true) { destroy(archetype, board.game) }
            assertSoftly {
                atraxa.hasKeyword("Flying") shouldBe true
                CombatUtil.canBlock(hawk, atraxa) shouldBe true
                board.projected(atraxa).uniqueAbilitiesList.map { it.grpId } shouldContainAll atraxaRows + FLYING_GRP_ID
                restored.annotationsList.destroyed(row.detailInt("effect_id")) shouldBe 1
            }
        }

        test("opposing Archetypes remove both sides and destroying one restores only its opponent's Flying") {
            val board =
                startPuzzleAtMain1(
                    ARCHETYPE_PUZZLE.replace(
                        "aibattlefield=Atraxa, Praetors' Voice",
                        "aibattlefield=Atraxa, Praetors' Voice;Archetype of Imagination",
                    ),
                )
            board.gameStart()
            val hawk = board.human.battlefield.card("Healer's Hawk")
            val atraxa = board.ai.battlefield.card("Atraxa, Praetors' Voice")

            fun flying(card: Card) =
                board.projected(card).uniqueAbilitiesList.any {
                    it.grpId == FLYING_GRP_ID ||
                        board.bridge.cardRepository
                            .findAbilityLocalization(it.grpId)
                            ?.keyword == "Flying"
                }
            assertSoftly {
                flying(hawk) shouldBe false
                flying(atraxa) shouldBe false
            }
            board.snapshotDiff(checkSba = true) { destroy(board.ai.battlefield.card("Archetype of Imagination"), board.game) }
            assertSoftly {
                flying(hawk) shouldBe true
                flying(atraxa) shouldBe false
                CombatUtil.canBlock(hawk, atraxa) shouldBe false
            }
        }

        for ((cardName, lost, kept) in listOf(
            Triple("Sylvan Caryatid", "Hexproof", "Defender" to 2),
            Triple("Samut, Voice of Dissent", "Haste", "Flash" to 7),
            Triple("Immerwolf", "Indestructible", "Intimidate" to 11),
        )) {
            test("$cardName losing $lost keeps its printed ${kept.first} row") {
                val board = startPuzzleAtMain1(printedKeywordPuzzle(cardName))
                board.gameStart()
                val card = board.human.battlefield.card(cardName)
                val printed = board.printedRows(card)
                val removed =
                    board.snapshotDiff(checkSba = true) {
                        card.addChangedCardKeywords(null, listOf(lost), false, board.game.nextTimestamp, null)
                    }
                val lostRows = printed.filter { it == PRINTED_ROWS.getValue(lost).second }
                val removedRows =
                    removed.persistentAnnotationsList
                        .filter { AnnotationType.RemoveAbility in it.typeList }
                        .flatMap { it.detailsList.first().valueInt32List }
                assertSoftly {
                    printed shouldContain kept.second
                    card.hasKeyword(lost) shouldBe false
                    card.hasKeyword(kept.first) shouldBe true
                    board.projected(card).uniqueAbilitiesList.map { it.grpId } shouldBe printed - lostRows.toSet()
                    removedRows shouldBe lostRows
                }
            }
        }

        test("granted keywords carry the row of a card that prints them") {
            val board = startPuzzleAtMain1(printedKeywordPuzzle("Grizzly Bears;" + PRINTED_ROWS.values.joinToString(";") { it.first }))
            board.gameStart()
            val bears = board.human.battlefield.card("Grizzly Bears")
            val granted =
                board.snapshotDiff(checkSba = true) {
                    bears.addChangedCardKeywords(PRINTED_ROWS.keys.toList(), null, false, board.game.nextTimestamp, null)
                }
            val rows = PRINTED_ROWS.values.map { it.second }
            assertSoftly {
                for ((keyword, printing) in PRINTED_ROWS) {
                    val card = board.human.battlefield.card(printing.first)
                    withClue(keyword) {
                        card.hasKeyword(keyword) shouldBe true
                        board.printedRows(card) shouldContain printing.second
                    }
                }
                board.projected(bears).uniqueAbilitiesList.map { it.grpId } shouldContainExactlyInAnyOrder rows
                granted.persistentAnnotationsList
                    .filter { AnnotationType.AddAbility_af5a in it.typeList && board.iid(bears) in it.affectedIdsList }
                    .flatMap { row -> row.detailsList.single { it.key == DetailKeys.GRPID }.valueInt32List } shouldContainExactlyInAnyOrder
                    rows
            }
        }
    })

/** Forge keyword name to a card that prints it and the row that card carries in its fixture. */
private val PRINTED_ROWS =
    mapOf(
        "Deathtouch" to ("Underdark Basilisk" to 1),
        "Double Strike" to ("Raging Redcap" to 3),
        "Haste" to ("Brazen Scourge" to 9),
        "Hexproof" to ("Gladecover Scout" to 10),
        "Indestructible" to ("Darksteel Colossus" to 104),
    )

private const val FLYING_GRP_ID = 8

/** The activated ability Presence of Gond grants to the enchanted creature. */
private const val PRESENCE_OF_GOND_GRANT_ROW = 97312

private fun Card.addSlimeCounter(board: Board) {
    addCounterInternal(CounterEnumType.SLIME, 1, board.human, true, null, AbilityKey.newMap())
}

private fun Board.iid(card: Card): Int = bridge.getOrAllocInstanceId(ForgeCardId(card.id)).value

private fun Board.printedRows(card: Card): List<Int> =
    bridge.cardRepository
        .findByGrpId(projected(card).grpId)!!
        .abilityIds
        .map { it.first }

private fun Board.projected(card: Card): GameObjectInfo =
    bridge
        .viewerProjectionCursor()
        .fullState!!
        .gameObjectsList
        .single { it.instanceId == iid(card) }

private fun GameStateMessage.objectFor(
    board: Board,
    card: Card,
): GameObjectInfo = gameObjectsList.single { it.instanceId == board.iid(card) }

private fun AnnotationInfo.detailInt(key: String): Int = detailsList.single { it.key == key }.getValueInt32(0)

private fun List<AnnotationInfo>.created(effectId: Int): Int =
    count { AnnotationType.LayeredEffectCreated in it.typeList && effectId in it.affectedIdsList }

private fun List<AnnotationInfo>.destroyed(effectId: Int): Int =
    count { AnnotationType.LayeredEffectDestroyed in it.typeList && effectId in it.affectedIdsList }

private fun printedKeywordPuzzle(cards: String) =
    """
    [metadata]
    Name:Printed Keyword Rows
    Goal:Demo
    Turns:3
    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    removesummoningsickness=true
    humanbattlefield=$cards
    humanlibrary=Plains;Plains
    ailibrary=Forest;Forest
    """

private const val SLUDGE_PUZZLE = """
    [metadata]
    Name:Ability Removal Capture
    Goal:Demo
    Turns:3
    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    removesummoningsickness=true
    humanbattlefield=Sludge Monster;Serra Angel;Steadfast Sentry
    humanlibrary=Plains;Plains
    ailibrary=Forest;Forest
"""

private const val FACE_DOWN_SLUDGE_PUZZLE = """
    [metadata]
    Name:Face-down Ability Removal Capture
    Goal:Demo
    Turns:3
    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=Sludge Monster
    humanbattlefield=Serra Angel|Id:1;Presence of Gond|AttachedTo:1
    humanlibrary=Plains;Plains
    ailibrary=Forest;Forest
"""

private const val FACE_DOWN_TETHER_PUZZLE = """
    [metadata]
    Name:Face-down Keyword Removal Capture
    Goal:Demo
    Turns:3
    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanbattlefield=Serra Angel|Id:1;Sky Tether|AttachedTo:1
    humanlibrary=Plains;Plains
    ailibrary=Forest;Forest
"""

private const val ARCHETYPE_PUZZLE = """
    [metadata]
    Name:Keyword Removal Capture
    Goal:Demo
    Turns:3
    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=40
    AILife=40
    removesummoningsickness=true
    humanbattlefield=Archetype of Imagination;Healer's Hawk
    humanlibrary=Plains;Plains
    aibattlefield=Atraxa, Praetors' Voice
    ailibrary=Forest;Forest
"""

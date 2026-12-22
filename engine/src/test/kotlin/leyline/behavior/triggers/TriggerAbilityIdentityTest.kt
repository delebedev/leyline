package leyline.behavior.triggers

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.bridge.bootstrap.GameBootstrap
import leyline.game.codes.DetailKeys
import leyline.testkit.FixturePinned
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import leyline.testkit.annotationsOfType
import leyline.testkit.detailUint
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

private const val AERID_FLYING = 8
private const val AERID_ENTERS_OR_DIES = 208216
private const val AERID_ACTIVATED = 208217
private const val DWALIN_FIRST_STRIKE = 6
private const val DWALIN_ENTERS_OR_ATTACKS = 205234
private const val REINFORCEMENTS_ENTERS = 99866
private const val NAKED_TIME_CHAPTER_II = 208659
private const val NAKED_TIME_CHAPTER_III = 208660

/** One stack ability: the grpIds its object carried and the grpids of its resolution annotations. */
private data class StackAbilityIdentity(
    val objectGrpIds: Set<Int>,
    val resolutionStartGrpIds: Set<Int>,
    val resolutionCompleteGrpIds: Set<Int>,
) {
    constructor(grpId: Int) : this(setOf(grpId), setOf(grpId), setOf(grpId))
}

/** Every stack ability whose source card is [sourceGrpId], in the order its object first appeared. */
private fun MatchFlowHarness.stackAbilitiesFrom(sourceGrpId: Int): List<StackAbilityIdentity> {
    val objects =
        allMessages
            .gameStateMessages()
            .flatMap { it.gameObjectsList }
            .filter { it.type == GameObjectType.Ability && it.objectSourceGrpId == sourceGrpId }
    val resolutionGrpIds = { type: AnnotationType, iid: Int ->
        allMessages
            .annotationsOfType(type)
            .filter { it.affectorId == iid }
            .mapTo(mutableSetOf()) { it.detailUint(DetailKeys.GRPID) }
    }
    return objects.map { it.instanceId }.distinct().map { iid ->
        StackAbilityIdentity(
            objects.filter { it.instanceId == iid }.mapTo(mutableSetOf()) { it.grpId },
            resolutionGrpIds(AnnotationType.ResolutionStart, iid),
            resolutionGrpIds(AnnotationType.ResolutionComplete, iid),
        )
    }
}

private fun MatchFlowHarness.uniqueAbilityGrpIds(cardName: String): List<Int> {
    val iid = human.battlefield.iid(cardName)
    return allMessages
        .gameStateMessages()
        .flatMap { it.gameObjectsList }
        .last { it.instanceId == iid }
        .uniqueAbilitiesList
        .map { it.grpId }
}

private val AERID_PUZZLE =
    """
    [metadata]
    Name:Aerid Enters And Dies
    Goal:Survive
    Turns:3
    Difficulty:Easy
    Description:Aerid Konstrari enters and then dies; Resolute Reinforcements enters.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Aerid Konstrari;Murder;Resolute Reinforcements
    humanbattlefield=Mountain;Forest;Forest;Forest;Swamp;Swamp;Swamp;Plains;Plains
    humanlibrary=Forest;Forest;Forest
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

private val DWALIN_PUZZLE =
    """
    [metadata]
    Name:Dwalin Enters And Attacks
    Goal:Survive
    Turns:5
    Difficulty:Easy
    Description:Dwalin, Weaponmaster enters, then attacks on the next turn.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Dwalin, Weaponmaster
    humanbattlefield=Mountain;Plains
    humanlibrary=Mountain;Mountain;Mountain
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

private val NAKED_TIME_PUZZLE =
    """
    [metadata]
    Name:The Naked Time Chapters
    Goal:Survive
    Turns:5
    Difficulty:Easy
    Description:The Naked Time reaches chapter II this turn and chapter III next turn.

    [state]
    ActivePlayer=Human
    ActivePhase=Upkeep
    HumanLife=20
    AILife=20

    humanbattlefield=The Naked Time|Counters:LORE=1;Mountain
    humanlibrary=Mountain;Mountain;Mountain;Mountain
    ailibrary=Forest;Forest;Forest;Forest
    """.trimIndent()

private val GOOD_DAY_PUZZLE =
    """
    [metadata]
    Name:A Good Day to Die
    Goal:Survive
    Turns:3
    Difficulty:Easy
    Description:A Good Day to Die pumps Grizzly Bears, then Murder kills them and the delayed draw triggers.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=A Good Day to Die;Murder
    humanbattlefield=Grizzly Bears;Swamp;Swamp;Swamp;Swamp
    humanlibrary=Swamp;Swamp;Swamp
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

/**
 * A triggered ability on the stack, and its ResolutionStart and ResolutionComplete, carry the trigger's own
 * catalog row (protocol: ResolutionStart.grpid). A trigger printed for two events ("enters or dies") is one
 * catalog row for both events. The fixtures pin that one-row shape; the Forge catalog prints a row per event.
 */
@FixturePinned
class TriggerAbilityIdentityTest :
    SessionTest({
        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
            TestCardRegistry.ensureCardRegistered("Aerid Konstrari")
            TestCardRegistry.ensureCardRegistered("Dwalin, Weaponmaster")
            TestCardRegistry.ensureCardRegistered("Resolute Reinforcements")
            TestCardRegistry.ensureCardRegistered("The Naked Time")
            TestCardRegistry.ensureCardRegistered("A Good Day to Die")
        }

        session("a delayed trigger made by a spell resolves under the spell's own row", puzzle = GOOD_DAY_PUZZLE) {
            val goodDayGrpId = TestCardRegistry.ensureCardRegistered("A Good Day to Die")
            val data = bridge.cardRepository.findByGrpId(goodDayGrpId)!!
            val spellRow =
                data.abilityIds
                    .zip(data.abilityCategories)
                    .single { (_, category) -> category == 4 }
                    .first.first

            castSpellByName("A Good Day to Die").shouldBeTrue()
            selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
            passUntilResolved()
            castSpellByName("Murder").shouldBeTrue()
            selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
            passUntil(maxPasses = 20) { stackAbilitiesFrom(goodDayGrpId).any { it.resolutionCompleteGrpIds.isNotEmpty() } }
                .shouldBeTrue()

            stackAbilitiesFrom(goodDayGrpId) shouldBe listOf(StackAbilityIdentity(spellRow))
        }

        session("an enters-or-dies trigger resolves under its own row for both events", puzzle = AERID_PUZZLE) {
            val aeridGrpId = TestCardRegistry.ensureCardRegistered("Aerid Konstrari")
            val reinforcementsGrpId = TestCardRegistry.ensureCardRegistered("Resolute Reinforcements")

            castSpellByName("Aerid Konstrari").shouldBeTrue()
            passUntilResolved()
            castSpellByName("Resolute Reinforcements").shouldBeTrue()
            passUntilResolved()
            val keywordAndRows = uniqueAbilityGrpIds("Aerid Konstrari")

            castSpellByName("Murder").shouldBeTrue()
            selectTargets(listOf(human.battlefield.iid("Aerid Konstrari")))
            passUntilResolved()

            assertSoftly {
                keywordAndRows shouldBe listOf(AERID_FLYING, AERID_ENTERS_OR_DIES, AERID_ACTIVATED)
                stackAbilitiesFrom(aeridGrpId) shouldBe
                    listOf(StackAbilityIdentity(AERID_ENTERS_OR_DIES), StackAbilityIdentity(AERID_ENTERS_OR_DIES))
                stackAbilitiesFrom(reinforcementsGrpId) shouldBe listOf(StackAbilityIdentity(REINFORCEMENTS_ENTERS))
            }
        }

        session("an enters-or-attacks trigger resolves under its own row for both events", puzzle = DWALIN_PUZZLE) {
            val dwalinGrpId = TestCardRegistry.ensureCardRegistered("Dwalin, Weaponmaster")

            castSpellByName("Dwalin, Weaponmaster").shouldBeTrue()
            passUntilResolved()
            passUntilTurn(3, maxPasses = 60)
            passUntil(maxPasses = 20) { phase() == "COMBAT_DECLARE_ATTACKERS" }.shouldBeTrue()
            declareAttackers(listOf(human.battlefield.iid("Dwalin, Weaponmaster")))
            passUntilResolved()

            assertSoftly {
                uniqueAbilityGrpIds("Dwalin, Weaponmaster") shouldBe listOf(DWALIN_FIRST_STRIKE, DWALIN_ENTERS_OR_ATTACKS)
                stackAbilitiesFrom(dwalinGrpId) shouldBe
                    listOf(StackAbilityIdentity(DWALIN_ENTERS_OR_ATTACKS), StackAbilityIdentity(DWALIN_ENTERS_OR_ATTACKS))
            }
        }

        session("Saga chapters resolve under their own chapter rows", puzzle = NAKED_TIME_PUZZLE) {
            val sagaGrpId = TestCardRegistry.ensureCardRegistered("The Naked Time")

            passUntil(maxPasses = 20) { stackAbilitiesFrom(sagaGrpId).any { it.resolutionCompleteGrpIds.isNotEmpty() } }.shouldBeTrue()
            passUntilTurn(3, maxPasses = 60)
            passUntil(maxPasses = 20) { stackAbilitiesFrom(sagaGrpId).count { it.resolutionCompleteGrpIds.isNotEmpty() } == 2 }
                .shouldBeTrue()

            stackAbilitiesFrom(sagaGrpId) shouldBe
                listOf(StackAbilityIdentity(NAKED_TIME_CHAPTER_II), StackAbilityIdentity(NAKED_TIME_CHAPTER_III))
        }
    })

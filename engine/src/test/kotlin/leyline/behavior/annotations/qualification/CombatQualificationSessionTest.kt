package leyline.behavior.annotations.qualification

import forge.game.staticability.StaticAbilityCantAttackBlock
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.codes.DetailKeys
import leyline.game.codes.QualificationType
import leyline.testkit.*
import leyline.testkit.CardDataDeriver
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.allPersistentAnnotations
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.KeyValuePairValueType
import wotc.mtgo.gre.external.messaging.Messages.Step

class CombatQualificationSessionTest :
    SessionTest({
        // protocol: Qualification.persistent, Qualification.core-keys
        session(
            "cast Pacifism emits can't attack and can't block Qualifications",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Pacifism
                humanbattlefield=Plains;Plains
                humanlibrary=Plains
                aibattlefield=Grizzly Bears
                ailibrary=Island
                """.trimIndent(),
        ) {
            val targetIid = ai.battlefield.iid("Grizzly Bears")
            val aura = human.hand.card("Pacifism")
            bridge.abilityRegistryFor(
                aura,
                CardDataDeriver.fromForgeCard(aura, "Pacifism").copy(
                    abilityIds = emptyList(),
                    abilityKinds = emptyList(),
                ),
            )

            val slice =
                after {
                    castSpellByName("Pacifism") shouldBe true
                    selectTargets(listOf(targetIid))
                    passUntilResolved()
                }

            val qualifications = slice.messages.allPersistentAnnotations().qualificationsFor(targetIid)
            val qualificationTypes = qualifications.map { it.detailInt(DetailKeys.QUALIFICATION_TYPE) }
            val qualificationGsm =
                slice.messages.gameStateMessages().single { gsm ->
                    gsm.persistentAnnotationsList.any { AnnotationType.Qualification in it.typeList }
                }
            val zoneTransferCategories =
                qualificationGsm.annotationsList
                    .filter { AnnotationType.ZoneTransfer_af5a in it.typeList }
                    .map { it.detailString(DetailKeys.CATEGORY) }
            val persistentTypes = qualificationGsm.persistentAnnotationsList.map { it.typeList.first() }
            val firstQualification = persistentTypes.indexOf(AnnotationType.Qualification)
            val attachment = persistentTypes.indexOf(AnnotationType.Attachment)

            assertSoftly {
                qualificationTypes shouldContain QualificationType.CantAttack.wireValue
                qualificationTypes shouldContain QualificationType.CantBlock.wireValue
                qualifications.singleQualification(QualificationType.CantAttack).affectorId shouldNotBe targetIid
                qualifications.singleQualification(QualificationType.CantBlock).affectorId shouldNotBe targetIid
                qualificationGsm.annotationsList.any { AnnotationType.ResolutionStart in it.typeList } shouldBe true
                qualificationGsm.annotationsList.any { AnnotationType.ResolutionComplete in it.typeList } shouldBe true
                zoneTransferCategories shouldContain "Resolve"
                firstQualification shouldNotBe -1
                attachment shouldNotBe -1
                firstQualification shouldBeLessThan attachment
                qualifications.forEach { qualification ->
                    qualification.detail(DetailKeys.SOURCE_PARENT)?.type shouldBe KeyValuePairValueType.Int32
                    qualification.detail(DetailKeys.GRPID)?.type shouldBe KeyValuePairValueType.Int32
                    qualification.detail(DetailKeys.QUALIFICATION_SUBTYPE)?.type shouldBe KeyValuePairValueType.Int32
                    qualification.detail(DetailKeys.QUALIFICATION_TYPE)?.type shouldBe KeyValuePairValueType.Int32
                }
            }
        }

        session(
            "creature entering without a sector under a sector blocking restriction keeps the game running",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Memnite
                humanbattlefield=Space Beleren|Counters:LOYALTY=3;Grizzly Bears
                humanlibrary=Plains
                aibattlefield=Runeclaw Bear
                ailibrary=Island
                """.trimIndent(),
        ) {
            activateAbility("Space Beleren", abilityIndex = 0) shouldBe true
            passUntilResolved()
            castSpellByName("Memnite") shouldBe true
            passUntilResolved()

            val sectorChoice = pendingPrompt()
            val memniteSectorBeforeChoice = human.battlefield.card("Memnite").sector
            val runeclawSector = ai.battlefield.card("Runeclaw Bear").sector
            val sectors = listOf("Alpha", "Beta", "Gamma")
            val otherSector = sectors.first { it != runeclawSector }
            val slice = after { respondToSelectN(listOf(sectors.indexOf(otherSector) + 1)) }
            val memniteQualifications =
                slice.messages.allPersistentAnnotations().qualificationsFor(human.battlefield.iid("Memnite"))

            assertSoftly {
                sectorChoice?.hasSelectNReq() shouldBe true
                memniteSectorBeforeChoice shouldBe null
                isGameOver() shouldBe false
                human.battlefield.card("Memnite").sector shouldBe otherSector
                memniteQualifications
                    .singleQualification(QualificationType.CantBeBlocked)
                    .detailIntList(DetailKeys.CANT_BE_BLOCKED_BY_OBJECTS) shouldBe listOf(ai.battlefield.iid("Runeclaw Bear"))
            }
        }

        // protocol: Qualification.source-left
        session(
            "sectors are lost when Space Beleren leaves, and with them the blocking restriction",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Memnite;Vindicate;Plains
                humanbattlefield=Space Beleren|Counters:LOYALTY=3;Plains;Swamp;Swamp
                humanlibrary=Plains
                aibattlefield=Runeclaw Bear
                ailibrary=Island
                """.trimIndent(),
            turns = 3,
        ) {
            activateAbility("Space Beleren", abilityIndex = 0) shouldBe true
            passUntilResolved()
            castSpellByName("Memnite") shouldBe true
            passUntilResolved()
            val sectors = listOf("Alpha", "Beta", "Gamma")
            val otherSector = sectors.first { it != ai.battlefield.card("Runeclaw Bear").sector }
            val assigned = after { respondToSelectN(listOf(sectors.indexOf(otherSector) + 1)) }
            val restriction =
                assigned.messages
                    .allPersistentAnnotations()
                    .qualificationsFor(human.battlefield.iid("Memnite"))
                    .singleQualification(QualificationType.CantBeBlocked)

            castSpellByName("Vindicate") shouldBe true
            val left =
                after {
                    selectTargets(listOf(human.battlefield.iid("Space Beleren")))
                    passUntilResolved()
                }
            val gsms = left.messages.gameStateMessages()
            val deleted = gsms.flatMap { it.diffDeletedPersistentAnnotationIdsList }
            // the client's persistent rows once the window's diffs are applied: none restricts Memnite any more
            val restrictionsAfter =
                gsms
                    .fold(mapOf<Int, AnnotationInfo>()) { rows, gsm ->
                        rows - gsm.diffDeletedPersistentAnnotationIdsList.toSet() + gsm.persistentAnnotationsList.associateBy { it.id }
                    }.values
                    .toList()
                    .qualificationsFor(human.battlefield.iid("Memnite"))
                    .filter { it.detailInt(DetailKeys.QUALIFICATION_TYPE) == QualificationType.CantBeBlocked.wireValue }

            val belerenLeftIid = human.graveyard.iid("Space Beleren")
            val memniteRestrictions =
                gsms
                    .flatMap { it.persistentAnnotationsList }
                    .qualificationsFor(human.battlefield.iid("Memnite"))
                    .filter { it.detailInt(DetailKeys.QUALIFICATION_TYPE) == QualificationType.CantBeBlocked.wireValue }

            assertSoftly {
                // the resolution's GSM deletes the row and no GSM re-creates it, under Beleren's new ID or any other
                gsms.filter { restriction.id in it.diffDeletedPersistentAnnotationIdsList } shouldHaveSize 1
                memniteRestrictions.shouldBeEmpty()
                gsms.flatMap { it.persistentAnnotationsList }.filter { it.affectorId == belerenLeftIid }.shouldBeEmpty()
                human.battlefield.card("Memnite").sector shouldBe null
                ai.battlefield.card("Runeclaw Bear").sector shouldBe null
                StaticAbilityCantAttackBlock.cantBlockBy(human.battlefield.card("Memnite"), ai.battlefield.card("Runeclaw Bear")) shouldBe
                    false
                deleted shouldContain restriction.id
                restrictionsAfter.shouldBeEmpty()
                isGameOver() shouldBe false
            }
        }

        session(
            "creature entering after Space Beleren left attacks through a sector blocking restriction",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Vindicate;Raging Goblin
                humanbattlefield=Space Beleren|Counters:LOYALTY=3;Grizzly Bears;Plains;Swamp;Swamp;Mountain
                humanlibrary=Plains
                aibattlefield=Runeclaw Bear
                ailibrary=Island
                """.trimIndent(),
            turns = 3,
        ) {
            activateAbility("Space Beleren", abilityIndex = 0) shouldBe true
            passUntilResolved()
            castSpellByName("Vindicate") shouldBe true
            selectTargets(listOf(human.battlefield.iid("Space Beleren")))
            passUntilResolved()
            castSpellByName("Raging Goblin") shouldBe true
            passUntilResolved()
            val goblinSector = human.battlefield.card("Raging Goblin").sector
            val startTurn = turn()

            var turnEnded = false
            val combat =
                after {
                    declareAttackers(listOf(human.battlefield.iid("Raging Goblin")))
                    turnEnded = passUntil { turn() > startTurn }
                }
            val combatSteps =
                combat.messages
                    .gameStateMessages()
                    .filter { it.turnInfo.turnNumber == startTurn }
                    .map { it.turnInfo.step }

            assertSoftly {
                goblinSector shouldBe null
                combatSteps shouldContain Step.DeclareBlock_a2cb
                combatSteps shouldContain Step.CombatDamage_a2cb
                turnEnded shouldBe true
                isGameOver() shouldBe false
            }
        }
    })

private fun List<AnnotationInfo>.qualificationsFor(instanceId: Int): List<AnnotationInfo> =
    filter { AnnotationType.Qualification in it.typeList && it.affectedIdsList == listOf(instanceId) }

private fun List<AnnotationInfo>.singleQualification(type: QualificationType): AnnotationInfo =
    single { it.detailInt(DetailKeys.QUALIFICATION_TYPE) == type.wireValue }

private fun AnnotationInfo.detail(key: String) = detailsList.firstOrNull { it.key == key }

private fun AnnotationInfo.detailInt(key: String): Int = detailsList.first { it.key == key }.getValueInt32(0)

private fun AnnotationInfo.detailString(key: String): String = detailsList.first { it.key == key }.getValueString(0)

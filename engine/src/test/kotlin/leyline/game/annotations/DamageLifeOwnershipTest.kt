package leyline.game.annotations

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.UnitTag
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.InMemoryCardRepository
import leyline.game.event.DamageSourceKind
import leyline.game.event.GameEvent
import leyline.game.mapping.ZoneIds
import leyline.game.state.GameBridge
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

class DamageLifeOwnershipTest :
    FunSpec({
        tags(UnitTag)

        fun damageFrame(
            events: List<GameEvent>,
            transfers: List<AppliedTransfer> = emptyList(),
        ) = GameBridge(cardRepository = InMemoryCardRepository()).let { bridge ->
            val transferResult =
                TransferResult(
                    transfers = transfers,
                    patchedObjects = emptyList(),
                    patchedZones = emptyList(),
                )
            val pipeline =
                AnnotationPipeline.computeAnnotations(
                    ctx = annotationContext(bridge, events = events, transferResult = transferResult),
                    transferResult = transferResult,
                    actingSeat = 1,
                )
            pipeline.annotations
        }

        fun resolvingSpellTransfer(
            forgeCardId: Int = 10,
            instanceId: Int = 200,
        ) = AppliedTransfer(
            origId = instanceId,
            newId = instanceId,
            category = TransferCategory.Resolve,
            srcZoneId = ZoneIds.STACK,
            destZoneId = ZoneIds.P1_GRAVEYARD,
            forgeCardId = ForgeCardId(forgeCardId),
            grpId = 105816,
            ownerSeatId = 1,
        )

        test("resolving player damage lands inside lifecycle before the stack exit") {
            val annotations =
                damageFrame(
                    events =
                        listOf(
                            GameEvent.DamageDealtToPlayer(
                                ForgeCardId(10),
                                SeatId(2),
                                amount = 3,
                                sourceKind = DamageSourceKind.SpellOrAbility,
                                changesLife = true,
                            ),
                            GameEvent.LifeChanged(SeatId(2), oldLife = 20, newLife = 17, damage = true),
                        ),
                    transfers = listOf(resolvingSpellTransfer()),
                )

            assertSoftly {
                annotations.map { it.getType(0) } shouldBe
                    listOf(
                        AnnotationType.ResolutionStart,
                        AnnotationType.DamageDealt_af5a,
                        AnnotationType.SyntheticEvent,
                        AnnotationType.ModifiedLife,
                        AnnotationType.ResolutionComplete,
                        AnnotationType.ZoneTransfer_af5a,
                    )
                annotations[1].detailInt("type") shouldBe 2
                annotations[3].detailInt("life") shouldBe -3
            }
        }

        // protocol: DamageDealt.spell-source, AnnotationOrdering.resolution-bracket
        test("damage uses the stack identity when cast and resolve are synthesized together") {
            val resolution = resolvingSpellTransfer(instanceId = 200).copy(newId = 300)
            val cast =
                resolution.copy(
                    origId = 100,
                    newId = resolution.origId,
                    category = TransferCategory.CastSpell,
                    srcZoneId = ZoneIds.P1_HAND,
                    destZoneId = ZoneIds.STACK,
                )
            val annotations =
                damageFrame(
                    events =
                        listOf(
                            GameEvent.DamageDealtToPlayer(
                                ForgeCardId(10),
                                SeatId(2),
                                amount = 3,
                                sourceKind = DamageSourceKind.SpellOrAbility,
                                changesLife = true,
                                precedingZoneMoves = 2,
                            ),
                        ),
                    transfers = listOf(cast, resolution),
                )

            val start = annotations.single { AnnotationType.ResolutionStart in it.typeList }
            val hit = annotations.single { AnnotationType.DamageDealt_af5a in it.typeList }
            assertSoftly {
                start.affectorId shouldBe resolution.origId
                hit.affectorId shouldBe start.affectorId
            }
        }

        test("resolving creature damage precedes lifecycle completion and atomic death transfer") {
            val targetDeath =
                AppliedTransfer(
                    origId = 300,
                    newId = 301,
                    category = TransferCategory.SbaDamage,
                    srcZoneId = ZoneIds.BATTLEFIELD,
                    destZoneId = ZoneIds.P2_GRAVEYARD,
                    forgeCardId = ForgeCardId(20),
                    grpId = 75504,
                    ownerSeatId = 2,
                )
            val annotations =
                damageFrame(
                    events =
                        listOf(
                            GameEvent.DamageDealtToCard(
                                sourceCardId = ForgeCardId(10),
                                targetCardId = ForgeCardId(20),
                                amount = 3,
                                sourceKind = DamageSourceKind.SpellOrAbility,
                            ),
                        ),
                    transfers = listOf(resolvingSpellTransfer(), targetDeath),
                )

            assertSoftly {
                annotations.map { it.getType(0) } shouldBe
                    listOf(
                        AnnotationType.ResolutionStart,
                        AnnotationType.DamageDealt_af5a,
                        AnnotationType.ResolutionComplete,
                        AnnotationType.ZoneTransfer_af5a,
                        AnnotationType.ObjectIdChanged,
                        AnnotationType.ZoneTransfer_af5a,
                    )
                annotations[1].detailInt("type") shouldBe 2
                annotations.takeLast(2).map { it.getType(0) } shouldBe
                    listOf(AnnotationType.ObjectIdChanged, AnnotationType.ZoneTransfer_af5a)
            }
        }

        test("fight damage stays inside the resolving spell lifecycle") {
            val annotations =
                damageFrame(
                    events =
                        listOf(
                            GameEvent.DamageDealtToCard(
                                sourceCardId = ForgeCardId(20),
                                targetCardId = ForgeCardId(30),
                                amount = 3,
                                sourceKind = DamageSourceKind.Fight,
                            ),
                            GameEvent.DamageDealtToCard(
                                sourceCardId = ForgeCardId(30),
                                targetCardId = ForgeCardId(20),
                                amount = 2,
                                sourceKind = DamageSourceKind.Fight,
                            ),
                        ),
                    transfers = listOf(resolvingSpellTransfer()),
                )

            annotations.map { it.getType(0) } shouldBe
                listOf(
                    AnnotationType.ResolutionStart,
                    AnnotationType.DamageDealt_af5a,
                    AnnotationType.DamageDealt_af5a,
                    AnnotationType.ResolutionComplete,
                    AnnotationType.ZoneTransfer_af5a,
                )
            annotations.slice(1..2).map { it.detailInt("type") } shouldBe listOf(3, 3)
        }

        test("activated ability damage stays inside its stack-ability lifecycle") {
            val annotations =
                damageFrame(
                    events =
                        listOf(
                            GameEvent.DamageDealtToPlayer(
                                ForgeCardId(10),
                                SeatId(2),
                                amount = 1,
                                sourceKind = DamageSourceKind.SpellOrAbility,
                                changesLife = true,
                            ),
                            GameEvent.LifeChanged(SeatId(2), oldLife = 20, newLife = 19, damage = true),
                            GameEvent.SpellResolved(
                                cardId = ForgeCardId(10),
                                hasFizzled = false,
                                isAbility = true,
                                abilityForgeId = 77,
                                abilityGrpId = 12345,
                            ),
                        ),
                )

            annotations.map { it.getType(0) } shouldBe
                listOf(
                    AnnotationType.ResolutionStart,
                    AnnotationType.DamageDealt_af5a,
                    AnnotationType.SyntheticEvent,
                    AnnotationType.ModifiedLife,
                    AnnotationType.ResolutionComplete,
                    AnnotationType.AbilityInstanceDeleted,
                )
        }

        test("multiple resolution owners do not guess damage ownership") {
            val annotations =
                damageFrame(
                    events =
                        listOf(
                            GameEvent.DamageDealtToPlayer(
                                ForgeCardId(10),
                                SeatId(2),
                                amount = 3,
                                sourceKind = DamageSourceKind.SpellOrAbility,
                                changesLife = true,
                            ),
                        ),
                    transfers =
                        listOf(
                            resolvingSpellTransfer(),
                            resolvingSpellTransfer(forgeCardId = 40, instanceId = 400),
                        ),
                )

            val damageIndex = annotations.indexOfFirst { AnnotationType.DamageDealt_af5a in it.typeList }
            val lastCompleteIndex = annotations.indexOfLast { AnnotationType.ResolutionComplete in it.typeList }
            damageIndex shouldBeGreaterThan lastCompleteIndex
        }

        test("aggregate player damage owns one canonical life narration") {
            val annotations =
                damageFrame(
                    listOf(
                        GameEvent.PhaseChanged(SeatId(1), phase = 3, step = 7),
                        GameEvent.DamageDealtToPlayer(
                            ForgeCardId(10),
                            SeatId(2),
                            amount = 2,
                            sourceKind = DamageSourceKind.Combat,
                            changesLife = true,
                        ),
                        GameEvent.DamageDealtToPlayer(
                            ForgeCardId(20),
                            SeatId(2),
                            amount = 3,
                            sourceKind = DamageSourceKind.Combat,
                            changesLife = true,
                        ),
                        GameEvent.LifeChanged(SeatId(2), oldLife = 20, newLife = 15, damage = true),
                    ),
                )

            annotations.map { it.getType(0) } shouldBe
                listOf(
                    AnnotationType.PhaseOrStepModified,
                    AnnotationType.DamageDealt_af5a,
                    AnnotationType.DamageDealt_af5a,
                    AnnotationType.SyntheticEvent,
                    AnnotationType.ModifiedLife,
                )
            annotations.last().detailInt("life") shouldBe -5
        }

        test("a spell gain names its stack identity even beside combat damage") {
            val rows =
                damageFrame(
                    listOf(
                        GameEvent.DamageDealtToPlayer(
                            ForgeCardId(20),
                            SeatId(2),
                            amount = 1,
                            sourceKind = DamageSourceKind.Combat,
                            changesLife = true,
                        ),
                        GameEvent.LifeChanged(SeatId(1), oldLife = 20, newLife = 23, source = ForgeCardId(10)),
                    ),
                    listOf(resolvingSpellTransfer()),
                )
            val gain = rows.single { AnnotationType.ModifiedLife in it.typeList && it.detailInt("life") == 3 }
            gain.affectorId shouldBe 200
        }

        // protocol: ModifiedLife.affector, AnnotationOrdering.resolution-bracket
        test("a lifelink creature that dies in a fight owns its gain inside the spell's resolution") {
            fun hit(
                from: Int,
                to: Int,
            ) = GameEvent.DamageDealtToCard(ForgeCardId(from), ForgeCardId(to), amount = 1, sourceKind = DamageSourceKind.Fight)
            val death =
                AppliedTransfer(
                    origId = 300,
                    newId = 301,
                    category = TransferCategory.SbaDamage,
                    srcZoneId = ZoneIds.BATTLEFIELD,
                    destZoneId = ZoneIds.P1_GRAVEYARD,
                    forgeCardId = ForgeCardId(20),
                    grpId = 75504,
                    ownerSeatId = 1,
                )
            val rows =
                damageFrame(
                    listOf(
                        hit(20, 30),
                        GameEvent.LifeChanged(SeatId(1), oldLife = 20, newLife = 21, source = ForgeCardId(20), lifelink = true),
                        hit(30, 20),
                    ),
                    listOf(resolvingSpellTransfer(), death),
                )
            val hits = rows.filter { AnnotationType.DamageDealt_af5a in it.typeList }
            val gain = rows.single { AnnotationType.ModifiedLife in it.typeList }
            assertSoftly {
                hits.size shouldBe 2
                gain.affectorId shouldBe hits.first().affectorId
                rows.indexOf(gain) shouldBeGreaterThan rows.indexOf(hits.last())
                rows.indexOfFirst { AnnotationType.ResolutionComplete in it.typeList } shouldBeGreaterThan rows.indexOf(gain)
            }
        }

        // protocol: ModifiedLife.affector
        test("an ability's own life gain names the ability beside the lifelink of its hit") {
            val creature = ForgeCardId(20)
            val rows =
                damageFrame(
                    listOf(
                        GameEvent.DamageDealtToCard(creature, ForgeCardId(30), amount = 2, sourceKind = DamageSourceKind.SpellOrAbility),
                        GameEvent.LifeChanged(SeatId(1), oldLife = 20, newLife = 22, source = creature, lifelink = true),
                        GameEvent.LifeChanged(SeatId(1), oldLife = 22, newLife = 25, source = creature, sourceAbilityForgeId = 91),
                        GameEvent.SpellResolved(creature, false, isTrigger = true, abilityForgeId = 91, abilityGrpId = 100),
                    ),
                )
            val hit = rows.single { AnnotationType.DamageDealt_af5a in it.typeList }
            val start = rows.single { AnnotationType.ResolutionStart in it.typeList }
            val gains = rows.filter { AnnotationType.ModifiedLife in it.typeList }
            assertSoftly {
                gains.map { it.detailInt("life") } shouldBe listOf(2, 3)
                gains.map { it.affectorId } shouldBe listOf(hit.affectorId, start.affectorId)
                rows.indexOf(gains.first()) shouldBeGreaterThan rows.indexOf(hit)
            }
        }

        test("single player damage still owns its life narration") {
            val annotations =
                damageFrame(
                    listOf(
                        GameEvent.DamageDealtToPlayer(
                            ForgeCardId(10),
                            SeatId(2),
                            amount = 3,
                            sourceKind = DamageSourceKind.Combat,
                            changesLife = true,
                        ),
                        GameEvent.LifeChanged(SeatId(2), oldLife = 20, newLife = 17, damage = true),
                    ),
                )

            annotations.map { it.getType(0) } shouldBe
                listOf(AnnotationType.DamageDealt_af5a, AnnotationType.SyntheticEvent, AnnotationType.ModifiedLife)
            annotations.last().detailInt("life") shouldBe -3
        }

        // protocol: ModifiedLife.affector
        test("each seat's loss and cue name its first life-changing hit") {
            fun hit(
                id: Int,
                seat: Int,
                life: Boolean,
            ) = GameEvent.DamageDealtToPlayer(
                ForgeCardId(id),
                SeatId(seat),
                amount = 1,
                sourceKind = DamageSourceKind.Combat,
                changesLife = life,
            )
            val hits = listOf(hit(10, 2, false), hit(11, 1, true), hit(12, 2, true), hit(13, 1, true))
            val lost =
                listOf(GameEvent.LifeChanged(SeatId(1), 20, 18, damage = true), GameEvent.LifeChanged(SeatId(2), 20, 19, damage = true))
            val rows = damageFrame(hits + lost)
            val hitRows = rows.filter { AnnotationType.DamageDealt_af5a in it.typeList }
            val losses = rows.filter { AnnotationType.ModifiedLife in it.typeList }
            val owners = listOf(hitRows[1].affectorId, hitRows[2].affectorId)
            assertSoftly {
                losses.sortedBy { it.getAffectedIds(0) }.map { it.affectorId } shouldBe owners
                losses.sortedBy { it.getAffectedIds(0) }.map { it.detailInt("life") } shouldBe listOf(-2, -1)
                rows.filter { AnnotationType.SyntheticEvent in it.typeList }.map { it.affectorId }.toSet() shouldBe owners.toSet()
            }
        }

        test("life loss without damage keeps generic narration") {
            val annotations = damageFrame(listOf(GameEvent.LifeChanged(SeatId(2), oldLife = 20, newLife = 18, damage = true)))

            annotations.map { it.getType(0) } shouldBe listOf(AnnotationType.ModifiedLife)
            annotations.single().detailInt("life") shouldBe -2
        }

        // protocol: ModifiedLife.affector
        test("a replacement doubles the loss without changing the hit or splitting attribution") {
            val rows =
                damageFrame(
                    listOf(
                        GameEvent.DamageDealtToPlayer(ForgeCardId(10), SeatId(2), 2, DamageSourceKind.Combat, changesLife = true),
                        GameEvent.LifeChanged(SeatId(2), oldLife = 20, newLife = 16, damage = true),
                    ),
                )
            val hit = rows.single { AnnotationType.DamageDealt_af5a in it.typeList }
            val loss = rows.single { AnnotationType.ModifiedLife in it.typeList }
            assertSoftly {
                hit.detailInt("damage") shouldBe 2
                loss.detailInt("life") shouldBe -4
                loss.affectorId shouldBe hit.affectorId
            }
        }

        test("a payment after doubled damage keeps its own cue and source") {
            val rows =
                damageFrame(
                    listOf(
                        GameEvent.DamageDealtToPlayer(ForgeCardId(10), SeatId(2), 2, DamageSourceKind.Combat, changesLife = true),
                        GameEvent.DamageDealtToPlayer(ForgeCardId(11), SeatId(2), 2, DamageSourceKind.Combat, changesLife = true),
                        GameEvent.LifeChanged(SeatId(2), oldLife = 20, newLife = 12, damage = true),
                        GameEvent.LifeChanged(SeatId(2), 12, 11, paidFor = GameEvent.CostPayer(ForgeCardId(12), manaAbility = true)),
                    ),
                )
            val hit = rows.first { AnnotationType.DamageDealt_af5a in it.typeList }
            val losses = rows.filter { AnnotationType.ModifiedLife in it.typeList }
            val payment = losses.single { it.detailInt("life") == -1 }
            assertSoftly {
                losses.single { it.detailInt("life") == -8 }.affectorId shouldBe hit.affectorId
                payment.affectorId shouldNotBe hit.affectorId
                rows.count { AnnotationType.SyntheticEvent in it.typeList && it.affectorId == payment.affectorId } shouldBe 1
            }
        }

        // protocol: ModifiedLife.affector
        test("a pain land's damage during a cost payment owns its loss once") {
            val rows =
                damageFrame(
                    listOf(
                        GameEvent.DamageDealtToPlayer(ForgeCardId(10), SeatId(1), 1, DamageSourceKind.SpellOrAbility, changesLife = true),
                        GameEvent.LifeChanged(SeatId(1), 20, 19, damage = true),
                    ),
                )
            val hit = rows.single { AnnotationType.DamageDealt_af5a in it.typeList }
            val loss = rows.single { AnnotationType.ModifiedLife in it.typeList }
            assertSoftly {
                loss.detailInt("life") shouldBe -1
                loss.affectorId shouldBe hit.affectorId
                rows.single { AnnotationType.SyntheticEvent in it.typeList }.affectorId shouldBe hit.affectorId
            }
        }

        // protocol: ModifiedLife.affector
        test("a hit that costs no life leaves the next life payment to its own source") {
            val rows =
                damageFrame(
                    listOf(
                        GameEvent.DamageDealtToPlayer(ForgeCardId(10), SeatId(1), 1, DamageSourceKind.SpellOrAbility, changesLife = true),
                        GameEvent.LifeChanged(
                            SeatId(1),
                            20,
                            19,
                            paidFor = GameEvent.CostPayer(ForgeCardId(12), manaAbility = true),
                        ),
                    ),
                )
            val hit = rows.single { AnnotationType.DamageDealt_af5a in it.typeList }
            val payment = rows.single { AnnotationType.ModifiedLife in it.typeList }
            assertSoftly {
                payment.detailInt("life") shouldBe -1
                payment.affectorId shouldNotBe hit.affectorId
                rows.single { AnnotationType.SyntheticEvent in it.typeList }.affectorId shouldBe payment.affectorId
            }
        }

        test("damage and unrelated life loss keep separate owned narration") {
            val annotations =
                damageFrame(
                    listOf(
                        GameEvent.DamageDealtToPlayer(
                            ForgeCardId(10),
                            SeatId(2),
                            amount = 3,
                            sourceKind = DamageSourceKind.Combat,
                            changesLife = true,
                        ),
                        GameEvent.LifeChanged(SeatId(2), oldLife = 20, newLife = 17, damage = true),
                        GameEvent.LifeChanged(SeatId(2), oldLife = 17, newLife = 15, source = ForgeCardId(11)),
                    ),
                )

            annotations.map { it.getType(0) } shouldBe
                listOf(
                    AnnotationType.DamageDealt_af5a,
                    AnnotationType.SyntheticEvent,
                    AnnotationType.ModifiedLife,
                    AnnotationType.ModifiedLife,
                )
            annotations
                .filter { AnnotationType.ModifiedLife in it.typeList }
                .map { it.detailInt("life") } shouldBe listOf(-3, -2)
        }

        test("damage that does not change life cannot own unrelated life loss") {
            val annotations =
                damageFrame(
                    listOf(
                        GameEvent.DamageDealtToPlayer(
                            ForgeCardId(10),
                            SeatId(2),
                            amount = 3,
                            sourceKind = DamageSourceKind.Combat,
                            changesLife = false,
                        ),
                        GameEvent.LifeChanged(SeatId(2), oldLife = 20, newLife = 18, damage = true),
                    ),
                )

            annotations.count { AnnotationType.DamageDealt_af5a in it.typeList } shouldBe 1
            annotations
                .filter { AnnotationType.ModifiedLife in it.typeList }
                .map { it.detailInt("life") } shouldBe listOf(-2)
        }
    })

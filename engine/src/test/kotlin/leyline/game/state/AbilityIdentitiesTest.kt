package leyline.game.state

import forge.card.CardStateName
import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.keyword.Keyword
import forge.game.trigger.WrappedAbility
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.types.AbilityDefinitionRef
import leyline.bridge.types.AbilityIdentitySource
import leyline.bridge.types.AbilityLookup
import leyline.bridge.types.AbilityLookupMiss
import leyline.game.codes.SlotKind
import leyline.game.data.AbilityLocalization
import leyline.game.data.KeywordAbilityIds
import leyline.game.data.SPELL_EFFECT_ABILITY_CATEGORY
import leyline.game.data.soleSpellEffectRow
import leyline.game.snapshot.PendingTriggerCapture
import leyline.game.snapshot.StackAbilityGrpIdResolver
import leyline.testkit.BoardTest
import leyline.testkit.TestCardInjector
import leyline.testkit.TestCardRegistry

class AbilityIdentitiesTest :
    BoardTest({

        test("each lookup names the source that answered and the ledger counts it by site") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val ninja = TestCardInjector.inject(bridge, 1, "Ninja of the Deep Hours", ZoneType.Hand).card
            val bondwarden = TestCardInjector.inject(bridge, 1, "Enduring Bondwarden", ZoneType.Battlefield).card
            val activated = ninja.spellAbilities.single { it.isActivatedAbility && !it.isManaAbility() }
            val backup =
                bondwarden
                    .getKeywords()
                    .first { it.keyword == Keyword.BACKUP }
                    .triggers
                    .single()
            val identities = bridge.abilityIdentities

            val activatedLookup = identities.lookup(ninja, activated)
            val definitionLookup = identities.lookup(bondwarden, AbilityDefinitionRef.Trigger(backup.definitionId))

            assertSoftly {
                (activatedLookup as AbilityLookup.Resolved).via shouldBe AbilityIdentitySource.Registry
                (definitionLookup as AbilityLookup.Resolved).via shouldBe AbilityIdentitySource.Registry
                identities.ledger.resolvedBySource() shouldContainKey "spell-ability/registry"
                identities.ledger.resolvedBySource() shouldContainKey "definition/registry"
            }
        }

        test("a delayed trigger's row from its spawning ability is counted at its own site") {
            val (bridge, game, _) =
                startWithBoard { _, human, _ ->
                    val source = addCard("Ba Sing Se", human, ZoneType.Battlefield)
                    val forest = addCard("Forest", human, ZoneType.Battlefield)
                    val earthbend = source.spellAbilities.single { it.api == ApiType.Earthbend }
                    earthbend.activatingPlayer = human
                    earthbend.targets.add(forest)
                    AbilityUtils.resolve(earthbend)
                }
            val trigger = game.triggerHandler.delayedTriggersSnapshot.first { it.spawningAbility?.api == ApiType.Earthbend }
            val identities = bridge.abilityIdentities

            fun counted() = identities.ledger.resolvedBySource()["spawning-trigger/spawning-ability"] ?: 0
            val before = counted()

            val row = identities.spawningTriggerAbilityGrpId(trigger)

            assertSoftly {
                row shouldNotBe null
                counted() - before shouldBe 1
            }
        }

        test("a spell's own ability resolves to its card's spell-effect row, and so does a delayed trigger it makes") {
            lateinit var spell: forge.game.card.Card
            val (bridge, game, _) =
                startWithBoard { _, human, _ ->
                    spell = addCard("A Good Day to Die", human, ZoneType.Hand)
                    val bears = addCard("Grizzly Bears", human, ZoneType.Battlefield)
                    val ability = spell.firstSpellAbility
                    ability.activatingPlayer = human
                    ability.targets.add(bears)
                    AbilityUtils.resolve(ability)
                }
            val identities = bridge.abilityIdentities
            val data = bridge.cardRepository.findByGrpId(bridge.cardRepository.findGrpIdByName("A Good Day to Die")!!)!!
            val spellRow =
                data.abilityIds
                    .zip(data.abilityCategories)
                    .single { (_, category) -> category == 4 }
                    .first.first
            val trigger = game.triggerHandler.delayedTriggersSnapshot.single { it.spawningAbility?.hostCard == spell }

            assertSoftly {
                identities.lookup(spell, spell.firstSpellAbility).valueOrNull()?.abilityGrpId shouldBe spellRow
                identities.spawningTriggerAbilityGrpId(trigger) shouldBe spellRow
            }
        }

        test("a definition the source card does not carry is a counted miss") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val pacifism = TestCardInjector.inject(bridge, 1, "Pacifism", ZoneType.Battlefield).card
            val identities = bridge.abilityIdentities

            val lookup = identities.lookup(pacifism, AbilityDefinitionRef.Trigger(Int.MAX_VALUE))

            assertSoftly {
                lookup shouldBe AbilityLookup.Missing(AbilityLookupMiss.NoRow)
                identities.ledger.missedByReason()["definition/no-row"] shouldBe 1
            }
        }

        test("a prompt answers with the mode chosen for its own invocation only") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val ninja = TestCardInjector.inject(bridge, 1, "Ninja of the Deep Hours", ZoneType.Hand).card
            val activated = ninja.spellAbilities.single { it.isActivatedAbility && !it.isManaAbility() }
            val identities = bridge.abilityIdentities
            identities.recordSelectedModalAbilityGrpId(activated.id, MODAL_ROW)

            val lookup = identities.lookupPrompt(ninja, activated)

            assertSoftly {
                (lookup as AbilityLookup.Resolved).via shouldBe AbilityIdentitySource.ModalChoice
                lookup.value.abilityGrpId shouldBe MODAL_ROW
                identities.ledger.resolvedBySource()["prompt/modal-choice"] shouldBe 1
                identities.lookupPrompt(ninja, ninja.firstSpellAbility).valueOrNull()?.abilityGrpId shouldNotBe MODAL_ROW
            }
        }

        test("a chosen mode stays until its root ability has been on the stack and left it") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val ninja = TestCardInjector.inject(bridge, 1, "Ninja of the Deep Hours", ZoneType.Hand).card
            val activated = ninja.spellAbilities.single { it.isActivatedAbility && !it.isManaAbility() }
            val identities = bridge.abilityIdentities

            fun mode() = identities.lookupPrompt(ninja, activated).valueOrNull()?.abilityGrpId
            identities.recordSelectedModalAbilityGrpId(activated.id, MODAL_ROW)

            identities.retainPendingTriggerAbilityIdentities(emptySet(), emptySet())
            val beforeStack = mode()
            identities.retainPendingTriggerAbilityIdentities(emptySet(), setOf(activated.id))
            val onStack = mode()
            identities.retainPendingTriggerAbilityIdentities(emptySet(), emptySet())

            assertSoftly {
                beforeStack shouldBe MODAL_ROW
                onStack shouldBe MODAL_ROW
                mode() shouldNotBe MODAL_ROW
            }
        }

        test("a modal trigger's chosen mode retires once its wrapped entry leaves the stack") {
            val board = startWithBoard { _, human, _ -> addCard("Charming Prince", human, ZoneType.Battlefield) }
            val (bridge, game, _) = board
            val prince = board.human.battlefield.card("Charming Prince")
            val trigger = prince.triggers.single { it.overridingAbility != null }
            val wrapped = WrappedAbility(trigger, trigger.overridingAbility, board.human)
            val modal = wrapped.wrappedAbility.rootAbility
            val identities = bridge.abilityIdentities
            identities.recordSelectedModalAbilityGrpId(modal.id, MODAL_ROW)

            game.stack.addAndUnfreeze(wrapped)
            PendingTriggerCapture.run(game, bridge)
            val onStack = identities.lookupPrompt(prince, modal).valueOrNull()?.abilityGrpId
            game.stack.remove(game.stack.first())
            PendingTriggerCapture.run(game, bridge)

            assertSoftly {
                PendingTriggerCapture.stackRootAbilityIds(game) shouldBe emptySet()
                onStack shouldBe MODAL_ROW
                identities.lookupPrompt(prince, modal).valueOrNull()?.abilityGrpId shouldNotBe MODAL_ROW
            }
        }

        test("a spell's stack entry resolves to its card; an ability's unrecorded entry stays a miss") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val bears = TestCardInjector.inject(bridge, 1, "Grizzly Bears", ZoneType.Hand).card
            val ninja = TestCardInjector.inject(bridge, 1, "Ninja of the Deep Hours", ZoneType.Battlefield).card
            val activated = ninja.spellAbilities.single { it.isActivatedAbility && !it.isManaAbility() }
            val bearsGrpId = bridge.resolveGrpId(bears)
            val ledger = bridge.abilityIdentities.ledger

            val spellRow = StackAbilityGrpIdResolver.resolveEntryAbilityGrpId(bears.firstSpellAbility, bears, bearsGrpId, bridge)
            StackAbilityGrpIdResolver.resolveEntryAbilityGrpId(activated, ninja, bridge.resolveGrpId(ninja), bridge)

            assertSoftly {
                spellRow shouldBe bearsGrpId
                ledger.resolvedBySource()["stack-entry/spell-card"] shouldBe 1
                ledger.missedByReason()["stack-entry/source-card-row"] shouldBe 1
            }
        }

        test("a spell whose card has no spell-effect row is an expected absence; an instant resolves to its row") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val bears = TestCardInjector.inject(bridge, 1, "Grizzly Bears", ZoneType.Hand).card
            val angel = TestCardInjector.inject(bridge, 1, "Serra Angel", ZoneType.Hand).card
            val shock = TestCardInjector.inject(bridge, 1, "Shock", ZoneType.Hand).card
            val identities = bridge.abilityIdentities

            val creatureSpell = identities.lookupPrompt(bears, bears.firstSpellAbility)
            val keywordCreatureSpell = identities.lookupPrompt(angel, angel.firstSpellAbility)
            val instantSpell = identities.lookupPrompt(shock, shock.firstSpellAbility)

            assertSoftly {
                creatureSpell shouldBe AbilityLookup.Missing(AbilityLookupMiss.NoSpellEffectRow)
                keywordCreatureSpell shouldBe AbilityLookup.Missing(AbilityLookupMiss.NoSpellEffectRow)
                (instantSpell as AbilityLookup.Resolved).via shouldBe AbilityIdentitySource.SpellEffectRow
                identities.ledger.absentByReason() shouldBe
                    mapOf("prompt/no-spell-effect-row" to 2, "spell-ability/no-spell-effect-row" to 2)
                identities.ledger.missedByReason() shouldBe emptyMap()
            }
        }

        test("a permanent's spell gets no row from a spell-effect keyword such as Ascend") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val ocelot = TestCardInjector.inject(bridge, 1, "Ocelot Pride", ZoneType.Hand).card
            val repo = TestCardRegistry.repo
            val grpId = repo.findGrpIdByName("Ocelot Pride")!!
            val forgeShape = repo.findByGrpId(grpId)!!
            // Ascend's catalog row is a spell-effect row; on a permanent it is the only one.
            repo.registerData(
                forgeShape.copy(
                    abilityIds = listOf(ASCEND_ROW to 0) + forgeShape.abilityIds,
                    abilityCategories = listOf(SPELL_EFFECT_ABILITY_CATEGORY) + forgeShape.abilityCategories,
                    abilityKinds = forgeShape.abilityKinds.take(1) + forgeShape.abilityKinds,
                ),
                "Ocelot Pride",
            )
            try {
                bridge.abilityIdentities.lookupPrompt(ocelot, ocelot.firstSpellAbility) shouldBe
                    AbilityLookup.Missing(AbilityLookupMiss.NoSpellEffectRow)
            } finally {
                repo.registerData(forgeShape, "Ocelot Pride")
            }
        }

        test("an Adventure spell and each split half resolve to their own face's spell-effect row") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val giant = TestCardInjector.inject(bridge, 1, "Bonecrusher Giant", ZoneType.Hand).card
            val fireIce = TestCardInjector.inject(bridge, 1, "Fire // Ice", ZoneType.Hand).card
            val repo = TestCardRegistry.repo
            val faceRows =
                listOf("Bonecrusher Giant", "Fire // Ice")
                    .flatMap { repo.findLinkedFaces(repo.findGrpIdByName(it)!!) }
                    .associate { face ->
                        repo.findNameByGrpId(face) to
                            repo
                                .findByGrpId(face)!!
                                .abilityIds
                                .single()
                                .first
                    }

            fun faceRow(name: String) = faceRows.getValue(name)

            fun spellRow(
                card: forge.game.card.Card,
                face: String,
            ) = bridge.abilityIdentities
                .lookupPrompt(card, card.allSpellAbilities.single { it.isSpell && it.cardState.name == face })

            assertSoftly {
                spellRow(giant, "Stomp").valueOrNull()?.abilityGrpId shouldBe faceRow("Stomp")
                spellRow(fireIce, "Fire").valueOrNull()?.abilityGrpId shouldBe faceRow("Fire")
                spellRow(fireIce, "Ice").valueOrNull()?.abilityGrpId shouldBe faceRow("Ice")
                spellRow(giant, "Bonecrusher Giant") shouldBe AbilityLookup.Missing(AbilityLookupMiss.NoSpellEffectRow)
            }
        }

        test("an Aura spell resolves to its Enchant keyword's row, after Flash") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val repo = TestCardRegistry.repo
            for (name in listOf("Pacifism", "Feather of Flight")) {
                val aura = TestCardInjector.inject(bridge, 1, name, ZoneType.Hand).card
                val enchantSlot = if (aura.hasKeyword(Keyword.FLASH)) 1 else 0
                val enchantRow = repo.findByGrpId(bridge.resolveGrpId(aura))!!.abilityIds[enchantSlot].first
                withClue(name) {
                    bridge.abilityIdentities
                        .lookupPrompt(aura, aura.firstSpellAbility)
                        .valueOrNull()
                        ?.abilityGrpId shouldBe enchantRow
                }
            }
        }

        test("an Aura cast with Disturb resolves to its back face's Enchant row") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val repo = TestCardRegistry.repo
            val geist = TestCardInjector.inject(bridge, 1, "Twinblade Geist", ZoneType.Graveyard).card
            val disturb =
                geist
                    .getKeywords()
                    .first { it.keyword == Keyword.DISTURB }
                    .abilities
                    .single()
            // Forge shows the back face while its spell is cast.
            geist.setState(CardStateName.Backside, true)
            bridge.evictAbilityRegistry(geist.id)

            val lookup = bridge.abilityIdentities.lookupPrompt(geist, disturb)

            val aura = repo.findByGrpId(repo.findGrpIdByNameAnyFace("Twinblade Invocation")!!)!!
            assertSoftly {
                (lookup as AbilityLookup.Resolved).via shouldBe AbilityIdentitySource.EnchantRow
                lookup.value.abilityGrpId shouldBe aura.abilityIds.first().first
            }

            // The row check expects Enchant for that source, and still catches another keyword's row.
            val agreement = RowAgreement(repo)
            val enchantRow = aura.abilityIds.first().first
            val disturbRow = repo.findKeywordAbilityGrpId(repo.findGrpIdByName("Twinblade Geist")!!, KeywordAbilityIds.DISTURB)!!
            assertSoftly {
                agreement.disagreement(disturb, enchantRow, AbilityIdentitySource.EnchantRow) shouldBe null
                agreement.disagreement(disturb, disturbRow, AbilityIdentitySource.EnchantRow) shouldNotBe null
                agreement.disagreement(disturb, enchantRow, AbilityIdentitySource.Registry) shouldNotBe null
            }
        }

        test("an instant or sorcery with Ascend resolves to its effect row, not Ascend's") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val secrets = TestCardInjector.inject(bridge, 1, "Secrets of the Golden City", ZoneType.Hand).card
            val repo = TestCardRegistry.repo
            val grpId = repo.findGrpIdByName("Secrets of the Golden City")!!
            val forgeShape = repo.findByGrpId(grpId)!!
            val effectRow = forgeShape.soleSpellEffectRow()!!
            // The catalog files Ascend's row under the spell-effect category, beside the effect's own row.
            repo.registerData(
                forgeShape.copy(
                    abilityIds = listOf(ASCEND_ROW to 0) + forgeShape.abilityIds,
                    abilityCategories = listOf(SPELL_EFFECT_ABILITY_CATEGORY) + forgeShape.abilityCategories,
                    abilityKinds = forgeShape.abilityKinds.take(1) + forgeShape.abilityKinds,
                ),
                "Secrets of the Golden City",
            )
            try {
                bridge.abilityIdentities
                    .lookupPrompt(secrets, secrets.firstSpellAbility)
                    .valueOrNull()
                    ?.abilityGrpId shouldBe effectRow
            } finally {
                repo.registerData(forgeShape, "Secrets of the Golden City")
            }
        }

        test("a spell with several effect rows targets under the rows that name targets, in clause order") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val repo = TestCardRegistry.repo

            /** The rows [name]'s targeting clauses take when the catalog splits its effect into [texts]. */
            fun clauseRows(
                name: String,
                vararg texts: String,
            ): List<Int?> {
                val card = TestCardInjector.inject(bridge, 1, name, ZoneType.Hand).card
                val forgeShape = repo.findByGrpId(repo.findGrpIdByName(name)!!)!!
                val rows = texts.indices.map { SPLIT_ROW + it }
                rows.zip(texts).forEach { (row, text) -> repo.registerAbilityLocalization(row, AbilityLocalization(text)) }
                repo.registerData(
                    forgeShape.copy(
                        abilityIds = rows.map { it to 0 },
                        abilityCategories = rows.map { SPELL_EFFECT_ABILITY_CATEGORY },
                        abilityKinds = rows.map { SlotKind.fromCategory(SPELL_EFFECT_ABILITY_CATEGORY) },
                    ),
                    name,
                )
                return try {
                    generateSequence(card.firstSpellAbility) { it.subAbility }
                        .filter { it.usesTargeting() }
                        .map {
                            bridge.abilityIdentities
                                .lookupPrompt(card, it)
                                .valueOrNull()
                                ?.abilityGrpId
                        }.toList()
                } finally {
                    repo.registerData(forgeShape, name)
                }
            }

            assertSoftly {
                clauseRows("Into the Flood Maw", "Gift a tapped Fish", "Return target creature.") shouldBe
                    listOf(SPLIT_ROW + 1, SPLIT_ROW + 1)
                clauseRows("Martial Glory", "Target creature gets +3/+0.", "Target creature gets +0/+3.") shouldBe
                    listOf(SPLIT_ROW, SPLIT_ROW + 1)
            }
        }
    }) {
    private companion object {
        const val SPLIT_ROW = 424_300
        const val MODAL_ROW = 424_242
        const val ASCEND_ROW = 165
    }
}

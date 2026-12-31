package leyline.game.state

import forge.card.CardStateName
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardFactory
import forge.game.cost.Cost
import forge.game.player.Player
import forge.game.spellability.AbilityActivated
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import leyline.bridge.types.ForgeCardId
import leyline.game.annotations.buildAbilityExhaustedAnnotations
import leyline.game.bundle.AbilityExhaustionFactsCapture
import leyline.game.mapping.FrameIdResolver
import leyline.game.snapshot.GsmSnapshot
import leyline.testkit.BoardTest

class AbilityExhaustionFactsTest :
    BoardTest({
        test("a later listing probes the inactive face of a same-ID replacement card") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Tangled Florahedron", human, ZoneType.Battlefield)
                }
            val zone = board.human.getZone(ZoneType.Battlefield)
            val original = zone.cards.single()
            val snapshot = GsmSnapshot.capture(board.game, board.bridge, "test-match", 21)
            val probed = mutableListOf<Card>()

            fun observe(card: Card) {
                val ability =
                    object : AbilityActivated(card, Cost("0", true), null) {
                        override fun setActivatingPlayer(player: Player?) {
                            super.setActivatingPlayer(player)
                            if (player === board.human) probed += card
                        }

                        override fun resolve() = Unit
                    }
                card.setEntityAttachedTo(board.human)
                ability.api = ApiType.Unattach
                ability.putParam("PrecostDesc", "Reconfigure")
                check(card.getState(CardStateName.Backside).addSpellAbility(ability))
            }

            observe(original)
            AbilityExhaustionFactsCapture.capture(snapshot, board.bridge)
            (probed.singleOrNull() === original) shouldBe true

            val replacement = CardFactory.getCard(original.paperCard, board.human, original.id, board.game)
            observe(replacement)
            zone.remove(original)
            zone.add(replacement)
            probed.clear()

            AbilityExhaustionFactsCapture.capture(snapshot, board.bridge)
            assertSoftly {
                (original == replacement && original !== replacement) shouldBe true
                (probed.singleOrNull() === replacement) shouldBe true
            }
        }

        test("the next listing sees an inactive-face ability installed during the previous probe") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Tangled Florahedron", human, ZoneType.Battlefield)
                }
            val card =
                board.human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single()
            val snapshot = GsmSnapshot.capture(board.game, board.bridge, "test-match", 21)
            card.setEntityAttachedTo(board.human)
            val probes = mutableListOf<String>()
            val unattach =
                object : AbilityActivated(card, Cost("0", true), null) {
                    override fun setActivatingPlayer(player: Player?) {
                        super.setActivatingPlayer(player)
                        if (player === board.human) probes += "off-state"
                    }

                    override fun resolve() = Unit
                }.apply {
                    api = ApiType.Unattach
                    putParam("PrecostDesc", "Reconfigure")
                    activatingPlayer = board.ai
                }
            var installed = false
            val first =
                object : AbilityActivated(card, Cost("0", true), null) {
                    override fun setActivatingPlayer(player: Player?) {
                        super.setActivatingPlayer(player)
                        if (player !== board.human) return
                        probes += "current"
                        if (!installed) {
                            installed = card.getState(CardStateName.Backside).addSpellAbility(unattach)
                        }
                    }

                    override fun resolve() = Unit
                }
            card.addSpellAbility(first)

            AbilityExhaustionFactsCapture.capture(snapshot, board.bridge)
            assertSoftly {
                installed shouldBe true
                card.spellAbilities.none { it === unattach } shouldBe true
                probes shouldBe listOf("current")
            }
            probes.clear()
            AbilityExhaustionFactsCapture.capture(snapshot, board.bridge)
            assertSoftly {
                probes shouldBe listOf("current", "off-state")
                (unattach.activatingPlayer === board.ai) shouldBe true
            }
        }

        test("facts defensively freeze final display rows") {
            val sourceId = ForgeCardId(11)
            val rows = mutableListOf(AbilityExhaustionFacts.Row(sourceId, 22, 3, 44))

            val facts = AbilityExhaustionFacts(rows)
            rows.clear()

            facts.rows shouldContainExactly listOf(AbilityExhaustionFacts.Row(sourceId, 22, 3, 44))
            shouldThrow<UnsupportedOperationException> {
                (facts.rows as MutableList).clear()
            }
        }

        test("shell materializes ordered used Boast, Exhaust, and Power Up rows before registry lookup") {
            var unrelatedId: ForgeCardId? = null
            var usherId: ForgeCardId? = null
            var jeongId: ForgeCardId? = null
            var lootId: ForgeCardId? = null
            var serpentId: ForgeCardId? = null
            val board =
                startWithBoard { _, human, _ ->
                    val unrelated = addCard("Grizzly Bears", human, ZoneType.Battlefield)
                    val usher = addCard("Usher of the Fallen", human, ZoneType.Battlefield)
                    val jeong = addCard("Jeong Jeong, the Deserter", human, ZoneType.Battlefield)
                    val loot = addCard("Loot, the Pathfinder", human, ZoneType.Battlefield)
                    val serpent = addCard("Serpent Specialist", human, ZoneType.Battlefield)
                    unrelatedId = ForgeCardId(unrelated.id)
                    usherId = ForgeCardId(usher.id)
                    jeongId = ForgeCardId(jeong.id)
                    lootId = ForgeCardId(loot.id)
                    serpentId = ForgeCardId(serpent.id)
                }
            val unrelatedForgeId = checkNotNull(unrelatedId)
            val usherForgeId = checkNotNull(usherId)
            val jeongForgeId = checkNotNull(jeongId)
            val lootForgeId = checkNotNull(lootId)
            val serpentForgeId = checkNotNull(serpentId)
            val bridge = board.bridge
            val usher = checkNotNull(bridge.findCard(usherForgeId))
            val jeong = checkNotNull(bridge.findCard(jeongForgeId))
            val loot = checkNotNull(bridge.findCard(lootForgeId))
            val serpent = checkNotNull(bridge.findCard(serpentForgeId))
            val boast = usher.allSpellAbilities.first { it.isBoast }
            val exhaust = jeong.allSpellAbilities.first { it.isExhaust }
            val manaExhaust = loot.manaAbilities.first { it.isExhaust }
            val powerUp = serpent.allSpellAbilities.first { it.isPowerUp }
            val unmappedExhaust =
                object : AbilityActivated(jeong, Cost("1", true), null) {
                    override fun resolve() = Unit
                }.also {
                    it.api = ApiType.Draw
                    it.putParam("Exhaust", "True")
                    jeong.addSpellAbility(it)
                }
            jeong.addStaticAbility(
                "Mode\$ Activations | ValidCard\$ Card.Self | ValidSA\$ Activated.Exhaust | Additional\$ 2",
            )
            usher.addAbilityActivated(boast)
            jeong.addAbilityActivated(exhaust)
            jeong.addAbilityActivated(unmappedExhaust)
            loot.addAbilityActivated(manaExhaust)
            serpent.addAbilityActivated(powerUp)
            val snapshot = GsmSnapshot.capture(board.game, bridge, "ability-exhaustion", 21)
            bridge.clearAbilityRegistryCacheForTesting()

            val frozen = AbilityExhaustionFactsCapture.capture(snapshot, bridge)

            assertSoftly {
                frozen.rows shouldContainExactly
                    listOf(
                        AbilityExhaustionFacts.Row(usherForgeId, 139868, 0, 374),
                        AbilityExhaustionFacts.Row(jeongForgeId, 192720, 2, 51),
                        AbilityExhaustionFacts.Row(lootForgeId, 176608, 0, 53),
                        AbilityExhaustionFacts.Row(serpentForgeId, 206280, 0, 51),
                    )
                bridge.cachedAbilityRegistryCardIds() shouldBe
                    setOf(usherForgeId, jeongForgeId, lootForgeId, serpentForgeId)
                bridge.cachedAbilityRegistryCardIds() shouldNotContain unrelatedForgeId
            }

            val cacheAfterCapture = bridge.cachedAbilityRegistryCardIds()
            val firstProjection = buildAbilityExhaustedAnnotations(frozen, FrameIdResolver(bridge.projectionIdentityWorkspace()))
            val retryProjection = buildAbilityExhaustedAnnotations(frozen, FrameIdResolver(bridge.projectionIdentityWorkspace()))
            jeong.addAbilityActivated(exhaust)
            val advanced = AbilityExhaustionFactsCapture.capture(snapshot, bridge)

            assertSoftly {
                firstProjection shouldBe retryProjection
                bridge.cachedAbilityRegistryCardIds() shouldBe cacheAfterCapture
                frozen.rows[1].usesRemaining shouldBe 2
                advanced.rows[1].usesRemaining shouldBe 1
            }
        }
    })

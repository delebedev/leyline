package leyline.game.snapshot

import forge.ImageKeys
import forge.StaticData
import forge.card.CardStateName
import forge.card.GamePieceType
import forge.game.card.Card
import forge.game.card.CardCloneStates
import forge.game.spellability.SpellAbility
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.DevCheck
import leyline.UnitTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.game.InMemoryCardRepository
import leyline.game.data.CardData
import leyline.game.data.CardRepository
import leyline.game.data.ForgeCardRepository
import leyline.game.state.GameBridge
import leyline.game.state.TokenIdentityRegistry

class GrpIdResolverTest :
    FunSpec({
        tags(UnitTag)

        test("resolves Forge flavor-name variants by display name") {
            val repo = InMemoryCardRepository()
            repo.register(12345, "The Terminus of Return")

            val card = Card(1, null, null)
            card.name = "The Soul Stone"
            card.currentState.flavorName = "The Terminus of Return"

            GrpIdResolver.resolve(card, repo) shouldBe 12345
        }

        test("resolves standard token names through token-only lookup") {
            val repo = InMemoryCardRepository()
            repo.register(87484, "Map")

            val card = Card(1, null, null)
            card.name = "Map Token"
            card.setGamePieceType(GamePieceType.TOKEN)

            GrpIdResolver.resolve(card, repo) shouldBe 87484
        }

        test("a card that makes two tokens of one name gives each its own identity") {
            GameBootstrap.initializeCardDatabase(quiet = true)
            val repo = ForgeCardRepository.open()
            val engine = Card(1, null, null)
            engine.name = "Wurmcoil Engine"
            val linked = requireNotNull(repo.findByGrpId(requireNotNull(repo.findGrpIdByName(engine.name)))).tokenGrpIds.values

            for (script in listOf("c_3_3_a_phyrexian_wurm_deathtouch", "c_3_3_a_phyrexian_wurm_lifelink")) {
                val wurm = Card(2, null, null)
                wurm.name = "Phyrexian Wurm Token"
                wurm.setImageKey(ImageKeys.TOKEN_PREFIX + script)
                wurm.setGamePieceType(GamePieceType.TOKEN)
                wurm.tokenSpawningAbility = SpellAbility.EmptySa(engine)

                val grpId = GrpIdResolver.resolve(wurm, repo)
                linked shouldContain grpId
                repo.findTokenScript(grpId) shouldBe script
            }
        }

        test("a granted ability's token is not taken for its host's own token of the same name") {
            GameBootstrap.initializeCardDatabase(quiet = true)
            val repo = ForgeCardRepository.open()
            // Elemental Mastery makes Young Pyromancer the host; its own Elemental has no haste.
            val host = Card(1, null, null)
            host.name = "Young Pyromancer"
            val elemental = Card(2, null, null)
            elemental.name = "Elemental Token"
            elemental.setImageKey(ImageKeys.TOKEN_PREFIX + "r_1_1_elemental_haste")
            elemental.setGamePieceType(GamePieceType.TOKEN)
            elemental.tokenSpawningAbility = SpellAbility.EmptySa(host)

            repo.findTokenScript(GrpIdResolver.resolve(elemental, repo)) shouldBe "r_1_1_elemental_haste"
        }

        test("resolves copy tokens whose copied permanent is also a token") {
            val repo = InMemoryCardRepository()
            repo.register(104161, "Rabbit")
            val source = Card(1, null, null)
            source.name = "Rabbit Token"
            source.setGamePieceType(GamePieceType.TOKEN)
            val copy = Card(2, null, null)
            copy.name = "Rabbit Token"
            copy.setGamePieceType(GamePieceType.TOKEN)
            copy.setCopiedPermanent(source)

            GrpIdResolver.resolve(copy, repo) shouldBe 104161
        }

        test("a copy token keeps the specialized face that shares its original card's artwork") {
            GameBootstrap.initializeCardDatabase(quiet = true)
            val repo = ForgeCardRepository.open()
            val paper = StaticData.instance().commonCards.getUniqueByName("Klement, Novice Acolyte")
            val prototype = Card(1, null, null)
            prototype.name = "Klement, Life Acolyte"
            prototype.setImageKey(paper.getImageKey(false) + ImageKeys.SPECFACE_W)
            prototype.setGamePieceType(GamePieceType.TOKEN)
            val token = Card(2, null, null)
            token.setGamePieceType(GamePieceType.TOKEN)
            token.setCopiedPermanent(prototype)

            GrpIdResolver.resolve(token, repo) shouldBe checkNotNull(repo.findGrpIdByNameAnyFace(prototype.name))
        }

        test("resolves cloned cards through their clone origin") {
            val repo = InMemoryCardRepository()
            repo.register(12345, "Doomsday Excruciator")
            val source = Card(1, null, null)
            source.name = "Doomsday Excruciator"
            val clone = Card(2, null, null)
            clone.name = "Unsupported Override Name"
            clone.setCloneOrigin(source)

            GrpIdResolver.resolve(clone, repo) shouldBe 12345
        }

        test("falls back for unmapped clone override names") {
            val repo = InMemoryCardRepository()
            val clone = Card(1, null, null)
            clone.name = "Unsupported Override Name"
            clone.cloneStates[1L] = CardCloneStates(clone, null)

            GrpIdResolver.resolve(clone, repo) shouldBe GameBridge.FALLBACK_GRPID
        }

        test("falls back for unmapped face-down original names") {
            val repo = InMemoryCardRepository()
            val card = Card(1, null, null)
            card.name = "Unsupported Face-Down Name"
            card.turnFaceDownNoUpdate()

            GrpIdResolver.resolve(card, repo) shouldBe GameBridge.FALLBACK_GRPID
        }

        test("resolves prepared-spell copies as castable spells, not tokens") {
            val repo = NameOnlyRepository()
            repo.register(12345, "Stormchaser Drake")

            val copy = Card(1, null, null)
            copy.setGamePieceType(GamePieceType.TOKEN)
            copy.addAlternateState(CardStateName.PreparedSpell, false)
            copy.setState(CardStateName.PreparedSpell, false)
            copy.name = "Stormchaser Drake"

            // The copy is TOKEN-piece-typed but represents a normal castable
            // spell: it must resolve through the prepared-spell branch, not
            // the token-name fallback (disabled here to pin the branch).
            GrpIdResolver.resolve(copy, repo) shouldBe 12345
        }

        test("resolves unmapped active faces via the original face name") {
            val repo = InMemoryCardRepository()
            repo.register(12345, "The Terminus of Return")

            val card = Card(1, null, null)
            card.addAlternateState(CardStateName.Flipped, false)
            card.setState(CardStateName.Flipped, false)
            card.name = "Unmapped Active Face"
            card.getOriginalState(CardStateName.Original)?.setName("The Terminus of Return")

            GrpIdResolver.resolve(card, repo) shouldBe 12345
        }

        test("caches token grpIds per instanceId and reuses them without re-resolution") {
            val repo = InMemoryCardRepository()
            repo.register(87484, "Map")
            val registry = TokenIdentityRegistry()

            val token = Card(1, null, null)
            token.name = "Map Token"
            token.setGamePieceType(GamePieceType.TOKEN)

            GrpIdResolver.resolve(token, repo, instanceId = 7, tokenRegistry = registry) shouldBe 87484

            // First resolution registered the grpId; the cache wins even when
            // a fresh resolution would fail (repo emptied, name changed).
            repo.clear()
            token.name = "Map Token Gone"
            GrpIdResolver.resolve(token, repo, instanceId = 7, tokenRegistry = registry) shouldBe 87484

            // The cache is per-instance: a fresh instance re-resolves and falls back.
            GrpIdResolver.resolve(token, repo, instanceId = 8, tokenRegistry = registry) shouldBe GameBridge.FALLBACK_GRPID
        }

        test("peek reads a registered token identity without registering one") {
            val repo = InMemoryCardRepository()
            repo.register(87484, "Map")
            val registry = TokenIdentityRegistry()
            val token = Card(1, null, null)
            token.name = "Map Token"
            token.setGamePieceType(GamePieceType.TOKEN)

            GrpIdResolver.peek(token, repo, instanceId = 7, tokenRegistry = registry) shouldBe 87484
            registry.resolve(7) shouldBe null

            registry.register(7, 99999)
            GrpIdResolver.peek(token, repo, instanceId = 7, tokenRegistry = registry) shouldBe 99999
        }

        test("a registered token shows what it copies while cloned, and its registered identity after") {
            val repo = InMemoryCardRepository()
            repo.register(200032166, "Vizier of Many Faces")
            repo.register(200012613, "Grizzly Bears")
            val registry = TokenIdentityRegistry()
            val vizier = Card(1, null, null)
            vizier.name = "Vizier of Many Faces"
            val token = Card(2, null, null)
            token.name = "Vizier of Many Faces"
            token.setGamePieceType(GamePieceType.TOKEN)
            token.setCopiedPermanent(vizier)
            GrpIdResolver.resolve(token, repo, instanceId = 7, tokenRegistry = registry) shouldBe 200032166

            token.name = "Grizzly Bears"
            token.cloneStates[1L] = CardCloneStates(token, null)
            GrpIdResolver.resolve(token, repo, instanceId = 7, tokenRegistry = registry) shouldBe 200012613
            GrpIdResolver.peek(token, repo, instanceId = 7, tokenRegistry = registry) shouldBe 200012613

            token.cloneStates.clear()
            token.name = "Vizier of Many Faces"
            GrpIdResolver.resolve(token, repo, instanceId = 7, tokenRegistry = registry) shouldBe 200032166
            registry.resolve(7) shouldBe 200032166
        }

        test("peek returns the fallback for an unresolvable card even under strict checks") {
            val repo = InMemoryCardRepository()
            val token = Card(1, null, null)
            token.name = "Unknown Token"
            token.setGamePieceType(GamePieceType.TOKEN)
            val card = Card(2, null, null)
            card.name = "Unknown Card"
            val strict = DevCheck.strict
            val strictPass = DevCheck.strictPass
            DevCheck.init(strict = true, strictPass = strictPass)
            try {
                GrpIdResolver.peek(token, repo, instanceId = 7, tokenRegistry = TokenIdentityRegistry()) shouldBe
                    GameBridge.FALLBACK_GRPID
                GrpIdResolver.peek(card, repo, instanceId = 8, tokenRegistry = TokenIdentityRegistry()) shouldBe
                    GameBridge.FALLBACK_GRPID
            } finally {
                DevCheck.init(strict = strict, strictPass = strictPass)
            }
        }
    })

/**
 * Minimal repository with only name lookup — the token-name and any-face
 * fallbacks stay at their interface defaults, so token resolution can only
 * succeed through a spawning-ability mapping (not exercised here) or the
 * prepared-spell branch.
 */
private class NameOnlyRepository : CardRepository {
    private val nameToGrpId = mutableMapOf<String, Int>()
    private val grpIdToName = mutableMapOf<Int, String>()

    fun register(
        grpId: Int,
        name: String,
    ) {
        nameToGrpId[name] = grpId
        grpIdToName[grpId] = name
    }

    override fun findByGrpId(grpId: Int): CardData? = null

    override fun findNameByGrpId(grpId: Int): String? = grpIdToName[grpId]

    override fun findGrpIdByName(name: String): Int? = nameToGrpId[name]

    override fun findAllGrpIds(): List<Int> = grpIdToName.keys.toList()
}

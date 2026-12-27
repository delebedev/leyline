package leyline.testkit

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.game.InMemoryCardRepository

/**
 * Closure-walk coverage for [FixtureCardLoader]: registering a card by
 * name brings its alternate faces (Adventure, DFC) and produced tokens
 * along automatically via fixture `linkedFaces` / `tokens` lists.
 */
class FixtureCardLoaderTest :
    FunSpec({

        tags(UnitTag)

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
        }

        test("registers adventure secondary face alongside primary") {
            val repo = InMemoryCardRepository()
            FixtureCardLoader.ensureCardRegistered(repo, "Ratcatcher Trainee")

            repo.findGrpIdByName("Ratcatcher Trainee") shouldBe 86845
            repo.findGrpIdByName("Pest Problem") shouldBe 86846
        }

        test("registers the back face of a transforming card") {
            val repo = InMemoryCardRepository()
            FixtureCardLoader.ensureCardRegistered(repo, "Delver of Secrets")

            repo.findGrpIdByName("Delver of Secrets") shouldBe 78378
            repo.findGrpIdByName("Insectile Aberration") shouldBe 78379
        }

        test("registering a token producer also registers the token") {
            val repo = InMemoryCardRepository()
            FixtureCardLoader.ensureCardRegistered(repo, "Resolute Reinforcements") shouldBe 93858
            repo.findGrpIdByName("Soldier") shouldBe 94161
        }

        test("registering the same plain card twice yields one entry") {
            val repo = InMemoryCardRepository()
            repeat(2) { FixtureCardLoader.ensureCardRegistered(repo, "Grizzly Bears") shouldBe 79334 }
            repo.registeredCount shouldBe 1
        }

        test("returns 0 for synthetic engine names absent from both Forge and fixtures") {
            val repo = InMemoryCardRepository()
            // Puzzle Goal is an internal Forge construct without a card-rules row.
            val grpId = FixtureCardLoader.ensureCardRegistered(repo, "Puzzle Goal")
            grpId shouldBe 0
        }
    })

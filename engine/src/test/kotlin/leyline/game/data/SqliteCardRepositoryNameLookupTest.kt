package leyline.game.data

import forge.ImageKeys
import forge.card.GamePieceType
import forge.game.card.Card
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.game.snapshot.GrpIdResolver
import org.jetbrains.exposed.v1.jdbc.Database
import java.io.File
import java.sql.DriverManager

/**
 * Verifies name + set resolution against a minimal stand-in card DB with the
 * same schema shape the client publishes (Cards + Localizations_enUS).
 *
 * Covers the Universes Within case: those printings are flagged
 * IsPrimaryCard=0, so an explicit set code must still resolve them.
 */
class SqliteCardRepositoryNameLookupTest :
    FunSpec({

        tags(UnitTag)

        fun insertCard(
            url: String,
            grpId: Int,
            titleId: Int,
            name: String,
            expansion: String,
            isPrimary: Int,
        ) {
            DriverManager.getConnection(url).use { conn ->
                conn.createStatement().use { st ->
                    st.executeUpdate("INSERT INTO Localizations_enUS(LocId, Formatted, Loc) VALUES ($titleId, 1, '$name')")
                    st.executeUpdate(
                        "INSERT INTO Cards(GrpId, TitleId, ExpansionCode, IsPrimaryCard) " +
                            "VALUES ($grpId, $titleId, '$expansion', $isPrimary)",
                    )
                }
            }
        }

        fun withDb(block: (SqliteCardRepository, String) -> Unit) {
            val dbFile = File.createTempFile("cardlookup", ".sqlite").apply { deleteOnExit() }
            val url = "jdbc:sqlite:${dbFile.absolutePath}"
            DriverManager.getConnection(url).use { conn ->
                conn.createStatement().use { st ->
                    st.executeUpdate("CREATE TABLE Localizations_enUS(LocId INT, Formatted INT, Loc TEXT);")
                    st.executeUpdate(
                        """
                        CREATE TABLE Cards(
                          GrpId INT PRIMARY KEY, TitleId INT,
                          Power TEXT DEFAULT '', Toughness TEXT DEFAULT '',
                          Colors TEXT DEFAULT '', Types TEXT DEFAULT '',
                          Subtypes TEXT DEFAULT '', Supertypes TEXT DEFAULT '',
                          AbilityIds TEXT DEFAULT '', HiddenAbilityIds TEXT DEFAULT '',
                          OldSchoolManaText TEXT DEFAULT '',
                          AbilityIdToLinkedTokenGrpId TEXT DEFAULT '',
                          IsToken INT DEFAULT 0, IsPrimaryCard INT DEFAULT 1,
                          IsDigitalOnly INT DEFAULT 0, IsRebalanced INT DEFAULT 0,
                          ExpansionCode TEXT DEFAULT '', CollectorNumber TEXT DEFAULT '', LinkedFaceType INTEGER DEFAULT 0,
                          LinkedFaceGrpIds TEXT DEFAULT ''
                        );
                        """.trimIndent(),
                    )
                }
            }
            block(SqliteCardRepository(Database.connect(url, "org.sqlite.JDBC")), url)
        }

        test("name + set resolves a non-primary-only printing (Universes Within)") {
            withDb { repo, url ->
                insertCard(url, grpId = 104694, titleId = 1, name = "Detect Intrusion", expansion = "OM1", isPrimary = 0)

                repo.findGrpIdByNameAndSet("Detect Intrusion", "OM1") shouldBe 104694
            }
        }

        test("name + set prefers the primary printing when both exist in the set") {
            withDb { repo, url ->
                insertCard(url, grpId = 200, titleId = 1, name = "Dual Print", expansion = "ABC", isPrimary = 0)
                insertCard(url, grpId = 201, titleId = 2, name = "Dual Print", expansion = "ABC", isPrimary = 1)

                repo.findGrpIdByNameAndSet("Dual Print", "ABC") shouldBe 201
            }
        }

        test("any-face lookup still prefers a primary row when names match") {
            withDb { repo, url ->
                insertCard(url, grpId = 200, titleId = 1, name = "Dual Print", expansion = "ABC", isPrimary = 1)
                insertCard(url, grpId = 201, titleId = 2, name = "Dual Print", expansion = "ABC", isPrimary = 0)

                repo.findGrpIdByNameAnyFace("Dual Print") shouldBe 200
            }
        }

        test("a copy with a new name can resolve a script token in a name-only catalog") {
            withDb { repo, url ->
                GameBootstrap.initializeCardDatabase(quiet = true)
                insertCard(url, grpId = 200, titleId = 1, name = "Treasure", expansion = "ABC", isPrimary = 0)
                DriverManager.getConnection(url).use { db ->
                    db.createStatement().use { it.executeUpdate("UPDATE Cards SET IsToken=1 WHERE GrpId=200") }
                }
                val prototype = Card(1, null, null)
                prototype.name = "Mishra's Warform"
                prototype.setImageKey(ImageKeys.TOKEN_PREFIX + "c_a_treasure_sac")
                prototype.setGamePieceType(GamePieceType.TOKEN)
                val copy = Card(2, null, null)
                copy.name = prototype.name
                copy.setGamePieceType(GamePieceType.TOKEN)
                copy.setCopiedPermanent(prototype)

                GrpIdResolver.resolve(copy, repo) shouldBe 200
            }
        }

        test("name + set still returns null when the card is absent from the set") {
            withDb { repo, url ->
                insertCard(url, grpId = 300, titleId = 1, name = "Detect Intrusion", expansion = "OM1", isPrimary = 0)

                repo.findGrpIdByNameAndSet("Detect Intrusion", "ZZZ") shouldBe null
            }
        }

        test("collector numbers select a specific card within a set and keep suffixes") {
            withDb { repo, url ->
                insertCard(url, 400, 1, "Forest", "ABC", 1)
                insertCard(url, 401, 2, "Forest", "ABC", 1)
                DriverManager.getConnection(url).use { db ->
                    db.createStatement().use { it.executeUpdate("UPDATE Cards SET CollectorNumber='01a' WHERE GrpId=400") }
                }
                assertSoftly {
                    repo.findPrintingGrpId("Forest", "ABC", "01a") shouldBe 400
                    repo.findPrintingGrpId("Forest", "ABC", "1") shouldBe null
                    repo.findPrintingGrpId("Island", "ABC", "01a") shouldBe null
                    repo.findGrpIdByName("Forest") shouldBe 401
                }
            }
        }

        test("reading a submitted printing does not change the default for another deck") {
            withDb { repo, url ->
                insertCard(url, 400, 1, "Forest", "OLD", 1)
                insertCard(url, 401, 2, "Forest", "NEW", 1)
                assertSoftly {
                    repo.findNameByGrpId(400) shouldBe "Forest"
                    repo.findGrpIdByName("Forest") shouldBe 401
                    repo.findGrpIdByNameAndSet("Forest", "OLD") shouldBe 400
                    repo.findGrpIdByName("Forest") shouldBe 401
                }
            }
        }

        test("resolved grpId round-trips back to its name") {
            withDb { repo, url ->
                insertCard(url, grpId = 104694, titleId = 1, name = "Detect Intrusion", expansion = "OM1", isPrimary = 0)

                val grpId = repo.findGrpIdByNameAndSet("Detect Intrusion", "OM1")
                grpId.shouldNotBeNull()
                repo.findNameByGrpId(grpId) shouldBe "Detect Intrusion"
            }
        }
    })

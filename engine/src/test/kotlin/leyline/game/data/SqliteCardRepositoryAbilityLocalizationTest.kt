package leyline.game.data

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import org.jetbrains.exposed.v1.jdbc.Database
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import java.io.File
import java.sql.DriverManager

class SqliteCardRepositoryAbilityLocalizationTest :
    FunSpec({
        tags(UnitTag)

        fun withRepository(block: (SqliteCardRepository, String) -> Unit) {
            val dbFile = File.createTempFile("ability-localization", ".sqlite").apply { deleteOnExit() }
            val url = "jdbc:sqlite:${dbFile.absolutePath}"
            DriverManager.getConnection(url).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeUpdate("CREATE TABLE Localizations_enUS(LocId INT, Formatted INT, Loc TEXT);")
                    statement.executeUpdate(
                        """
                        CREATE TABLE Abilities(
                          Id INT PRIMARY KEY, BaseId INT DEFAULT 0, TextId INT DEFAULT 0,
                          OldSchoolManaText TEXT, ModalChildIds TEXT,
                          Category INT DEFAULT 0, SubCategory INT DEFAULT 0, NumericAid INT DEFAULT 0
                        );
                        """.trimIndent(),
                    )
                }
            }
            block(SqliteCardRepository(Database.connect(url, "org.sqlite.JDBC")), url)
        }

        test("ability localization selects formatted text and resolves mana cost") {
            withRepository { repository, url ->
                DriverManager.getConnection(url).use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeUpdate("INSERT INTO Localizations_enUS VALUES (21, 0, 'Internal template');")
                        statement.executeUpdate("INSERT INTO Localizations_enUS VALUES (21, 1, 'Choose one');")
                        statement.executeUpdate("INSERT INTO Abilities VALUES (7, 0, 21, 'o2oU', NULL, 8, 0, 1);")
                    }
                }

                repository.findAbilityLocalization(7) shouldBe
                    AbilityLocalization(
                        text = "Choose one",
                        manaCost = listOf(ManaColor.Generic to 2, ManaColor.Blue_afc9 to 1),
                    )
                repository.findAbilityInfo(7)?.numericAid shouldBe 1
            }
        }

        test("ability localization returns null when either row is missing") {
            withRepository { repository, url ->
                DriverManager.getConnection(url).use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeUpdate("INSERT INTO Abilities VALUES (7, 0, 21, NULL, NULL, 8, 0, 0);")
                    }
                }

                repository.findAbilityLocalization(7) shouldBe null
                repository.findAbilityLocalization(8) shouldBe null
            }
        }

        test("an entry choice lookup skips earlier statics and does not accept a later trigger") {
            withRepository { repository, url ->
                DriverManager.getConnection(url).use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeUpdate(
                            """
                            INSERT INTO Localizations_enUS VALUES
                              (21, 1, 'Flying'),
                              (22, 1, 'As CARDNAME enters, look at a hand, then choose a card type.'),
                              (23, 1, 'At your end step, choose a card type.'),
                              (24, 1, 'As CARDNAME enters, choose artifact or enchantment.');
                            """.trimIndent(),
                        )
                        statement.executeUpdate(
                            """
                            INSERT INTO Abilities (Id, TextId, Category) VALUES
                              (7, 21, 3), (8, 22, 3), (9, 23, 2), (10, 24, 3);
                            """.trimIndent(),
                        )
                    }
                }
                val card =
                    CardData(
                        grpId = 250,
                        titleId = 20,
                        power = "2",
                        toughness = "2",
                        colors = emptyList(),
                        types = emptyList(),
                        subtypes = emptyList(),
                        supertypes = emptyList(),
                        abilityIds = listOf(7 to 21, 8 to 22),
                        manaCost = emptyList(),
                    )
                assertSoftly {
                    repository.findChoiceAbilityGrpId(card, requireEntryChoice = true) shouldBe 8
                    repository.findChoiceAbilityGrpId(card.copy(abilityIds = listOf(7 to 21, 9 to 23)), requireEntryChoice = true) shouldBe
                        null
                    repository.findChoiceAbilityGrpId(card.copy(abilityIds = listOf(7 to 21, 10 to 24)), requireEntryChoice = true) shouldBe
                        10
                    repository.findChoiceAbilityGrpId(card) shouldBe 7
                }
            }
        }
    })

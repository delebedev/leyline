package leyline.game.bundle

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import leyline.UnitTag
import leyline.tooling.knowngaps.KnownGapList
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.KeyValuePairInfo
import java.io.File

/**
 * Enforces the executable Fields table rule in `docs/protocol/authoring.md`: every detail key an annotation
 * carries is listed in the `## Fields` table of `docs/protocol/annotations/<Type>.md` for one of its types.
 */
class AnnotationDetailKeyCheckTest :
    FunSpec({
        tags(UnitTag)

        fun annotation(
            vararg types: AnnotationType,
            keys: List<String>,
        ) = AnnotationInfo
            .newBuilder()
            .setId(7)
            .addAllType(types.toList())
            .addAllDetails(keys.map { KeyValuePairInfo.newBuilder().setKey(it).build() })
            .build()

        fun reports(
            check: AnnotationDetailKeyCheck,
            vararg annotations: AnnotationInfo,
        ): List<String> =
            mutableListOf<String>().also { out ->
                check.check(GameStateMessage.newBuilder().addAllPersistentAnnotations(annotations.toList()).build()) { out += it }
            }

        val page =
            """
            ## Fields

            | Field | Role |
            |---|---|
            | `affectorId` | Source. |
            | `affectedIds` | Recipients. |
            | `grpid`, `effect_id` | Identity. |
            | `<instanceId>` keys | One per permanent. |

            ## Identity model
            """.trimIndent()

        test("every annotation page's Fields table is readable") {
            AnnotationFields.pages.size shouldBeGreaterThan 30
        }

        test("a Fields row in no known form fails the page") {
            shouldThrow<IllegalArgumentException> {
                AnnotationFields.parse("X.md", page.replace("| `grpid`, `effect_id` |", "| grpid and more |"))
            }.message shouldContain "unreadable Fields row"
        }

        test("an emitted key the page does not list fails; listed, instance-id and unpaged keys pass") {
            val fields = mapOf(AnnotationType.AddAbility_af5a to AnnotationFields.parse("AddAbility.md", page)!!)
            val check = AnnotationDetailKeyCheck(fields, knownGaps = emptySet())
            assertSoftly {
                reports(check, annotation(AnnotationType.AddAbility_af5a, keys = listOf("grpid", "effect_id", "305"))).shouldBeEmpty()
                reports(check, annotation(AnnotationType.LayeredEffect, keys = listOf("anything"))).shouldBeEmpty()
                reports(check, annotation(AnnotationType.AddAbility_af5a, AnnotationType.LayeredEffect, keys = listOf("extra")))
                    .single() shouldContain "AddAbility carries detail key 'extra'"
            }
        }

        test("a listed pair passes and is recorded for the gate's stale check") {
            val fields = mapOf(AnnotationType.AddAbility_af5a to AnnotationFields.parse("AddAbility.md", page)!!)
            val check = AnnotationDetailKeyCheck(fields, knownGaps = setOf("AddAbility" to "extra"))
            reports(check, annotation(AnnotationType.AddAbility_af5a, keys = listOf("extra"))).shouldBeEmpty()
            check.knownSeen shouldBe sortedSetOf("AnnotationDetailKey | AddAbility | extra")
        }

        test("a listed pair is recorded for every paged type that carries it") {
            val parsed = AnnotationFields.parse("X.md", page)!!
            val fields = mapOf(AnnotationType.AddAbility_af5a to parsed, AnnotationType.LayeredEffect to parsed)
            val check = AnnotationDetailKeyCheck(fields, knownGaps = setOf("AddAbility" to "extra", "LayeredEffect" to "extra"))
            reports(check, annotation(AnnotationType.AddAbility_af5a, AnnotationType.LayeredEffect, keys = listOf("extra"))).shouldBeEmpty()
            check.knownSeen shouldBe sortedSetOf("AnnotationDetailKey | AddAbility | extra", "AnnotationDetailKey | LayeredEffect | extra")
        }

        test("only the first table under Fields is read") {
            val later = page.replace("## Identity model", "Prose after the table.\n\n| `notAKey` | Another table. |\n\n## Identity model")
            AnnotationFields.parse("X.md", later)!!.allows("notAKey") shouldBe false
        }

        test("the known list is well formed and names only keys its page still leaves out") {
            val file = File(System.getProperty("leyline.content.root"), "data/simclient/known-annotation-detail-keys.txt")
            val list = KnownGapList.read(file)
            val pages = AnnotationFields.pages.mapKeys { AnnotationDetailKeyCheck.pageName(it.key) }
            assertSoftly {
                list.malformed.shouldBeEmpty()
                KnownAnnotationDetailKeys.parse(file.readLines()).size shouldBe list.issueByKey.size
                KnownAnnotationDetailKeys
                    .parse(file.readLines())
                    .filter { (name, key) ->
                        pages[name]?.allows(key) != false
                    }.shouldBeEmpty()
            }
        }
    })

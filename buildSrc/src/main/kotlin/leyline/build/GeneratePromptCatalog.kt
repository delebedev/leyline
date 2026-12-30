package leyline.build

import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

/** Generates constants and optional question shapes without shipping a catalog reader in the engine. */
abstract class GeneratePromptCatalog : DefaultTask() {
    @get:InputFile
    abstract val catalog: RegularFileProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun generate() {
        val data = JsonSlurper().parse(catalog.get().asFile) as Map<*, *>
        require(data.keys == setOf("ids", "optionalAction")) { "Expected ids and optionalAction in prompts.json" }
        val ids = data["ids"] as Map<*, *>
        val constants = ids.entries.map { (key, id) ->
            require(key is String && key.matches(Regex("[A-Z][A-Z0-9_]*")) && id is Int && id > 0) {
                "Invalid prompt ID: $key = $id"
            }
            "    const val $key = $id"
        }

        // IDs can be shared across requests. Within a decision family the inverse must be unique.
        val used = mutableSetOf<Int>()
        fun resolve(name: Any?): Int {
            val id = ids[name] as? Int ?: error("Unknown optional prompt: $name")
            require(used.add(id)) { "Duplicate optional prompt ID $id ($name)" }
            return id
        }

        val shapes = (data["optionalAction"] as Map<*, *>).entries.map { (kind, raw) ->
            require(kind is String && kind.matches(Regex("[a-z][A-Za-z0-9]*"))) { "Invalid decision name: $kind" }
            val shape = raw as Map<*, *>
            val expression = when (shape.keys) {
                setOf("recipient") -> "RecipientPrompt(${resolve(shape["recipient"])})"
                setOf("plain") -> "SimplePrompt(${resolve(shape["plain"])})"
                setOf("fixed"), setOf("fixed", "variable") -> {
                    val fixed = shape["fixed"] as Map<*, *>
                    require(fixed.isNotEmpty()) { "$kind needs a fixed amount" }
                    val pairs = fixed.entries.joinToString { (amount, name) ->
                        require(amount is String && amount.matches(Regex("[1-9][0-9]*"))) { "Invalid amount: $amount" }
                        "${amount.toInt()} to ${resolve(name)}"
                    }
                    val variable = if ("variable" in shape) ", ${resolve(shape["variable"])}" else ""
                    "CountedPrompt(mapOf($pairs)$variable)"
                }
                else -> error("Unknown optional prompt shape: $kind")
            }
            "    val $kind = $expression"
        }
        require(shapes.isNotEmpty()) { "Empty optionalAction catalog" }
        writeObject("game.mapping", "PromptIds", constants)
        writeObject("bridge.interaction", "OptionalPromptCatalog", shapes, "internal ")
    }

    private fun writeObject(pkg: String, name: String, rows: List<String>, visibility: String = "") {
        val file = output.get().asFile.resolve("leyline/${pkg.replace('.', '/')}/$name.kt")
        file.parentFile.mkdirs()
        file.writeText(
            "// Generated from engine/prompts.json.\npackage leyline.$pkg\n\n" +
                "${visibility}object $name {\n${rows.joinToString("\n")}\n}\n",
        )
    }
}

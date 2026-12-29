package leyline.testkit

import com.google.protobuf.Descriptors.EnumValueDescriptor
import com.google.protobuf.Message
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.acceptance.AcceptancePaths
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import java.nio.file.Files
import java.nio.file.Path

/**
 * Interprets authored protocol obligations over one scripted interaction's emitted messages.
 * Frames require one message and preserve each wire list’s order; counts cover the complete stream.
 * Windows constrain events strictly between bound witnesses, including within one message.
 * Runtime identities bind between events instead of depending on catalog-specific numbers.
 * Scenario execution is owned by the acceptance executor, not this checker.
 */
class ProtocolContract private constructor(
    val name: String,
    val suite: String,
    val scenario: String,
    private val frames: List<List<Map<String, Any?>>>,
    private val counts: List<Map<String, Any?>>,
    private val windows: List<Map<String, Any?>>,
    /** Generic mutations this contract deliberately accepts, as `drop <event>` or `alter <event> <selector>`. */
    internal val accepts: Set<String>,
) {
    internal val events: List<Map<String, Any?>> get() = frames.flatten()

    fun verify(messages: List<GREToClientMessage>) {
        bind(messages)
    }

    /**
     * Selects one matching start, then checks the first eligible event at each step.
     * An explicit `where` skips unrelated interactions without skipping contradictory
     * fields on the selected interaction. Later frames may continue in the same message.
     * Returns the event bound to each contract event id.
     */
    internal fun bind(messages: List<GREToClientMessage>): Map<String, ContractEvent> {
        val projection = projectContract(messages)
        val events = projection.events
        val bound = mutableMapOf<String, ContractEvent>()
        val consumed = mutableMapOf<String, ContractPosition>()
        var earliestMessage = 0
        // ponytail: one matching start per scripted interaction; add occurrence selection when a scenario repeats indistinguishable starts.
        for (frame in frames) {
            var messageIndex: Int? = null
            for (pattern in frame) {
                val id = pattern["id"] as String
                val index =
                    events.indices.firstOrNull { index ->
                        events[index].position.messageIndex >= earliestMessage &&
                            (messageIndex == null || events[index].position.messageIndex == messageIndex) &&
                            (consumed[events[index].position.wireList]?.precedes(events[index].position) != false) &&
                            kindMatches(events[index], pattern) &&
                            (
                                pattern["where"] == null ||
                                    matches(events[index], pattern["where"].map() + ("type" to pattern["type"]), bound)
                            ) &&
                            (pattern["where"] != null || bound.isNotEmpty() || matches(events[index], pattern, bound)) &&
                            (
                                pattern["sameRow"] == null ||
                                    events[index].values["annotationId"] == bound[pattern["sameRow"]]?.values?.get("annotationId")
                            )
                    }
                withClue("$name: required event $id after ${bound.keys.lastOrNull()}") { index shouldNotBe null }
                val event = events[index!!]
                withClue("$name: $id has contradictory fields or identity; expected=$pattern actual=${event.values}") {
                    matches(event, pattern, bound) shouldBe true
                }
                bound[id] = event
                messageIndex = event.position.messageIndex
                earliestMessage = event.position.messageIndex
                consumed[event.position.wireList] = event.position
            }
        }
        for (count in counts) {
            val pattern = count["match"].map()
            withClue("$name: exact count for $pattern") {
                events.count { matches(it, pattern, bound) } shouldBe count["exactly"]
            }
        }
        verifyWindows(projection, bound)
        return bound
    }

    private fun verifyWindows(
        projection: ContractProjection,
        bound: Map<String, ContractEvent>,
    ) {
        val events = projection.events
        for (window in windows) {
            val start = bound.getValue((window["after"] ?: window["holds"] ?: window["retires"]) as String)
            val end = bound.getValue((window["before"] ?: window["until"] ?: window["at"]) as String)
            withClue("$name: window ${window["id"]} between ${start.position} and ${end.position}") {
                if (window["retires"] != null) {
                    val firstRemoval =
                        projection.removals.firstOrNull {
                            it.rowId == start.values["annotationId"] && it.messageIndex >= start.position.messageIndex
                        }
                    firstRemoval?.messageIndex shouldBe end.position.messageIndex
                } else if (window["holds"] != null) {
                    val rowId = start.values["annotationId"]
                    projection.removals.none { removal ->
                        removal.rowId == rowId && removal.breaksHold(start.position, end.position)
                    } shouldBe true
                } else {
                    withClue("window anchors require observable wire order") {
                        start.position.precedes(end.position) shouldBe true
                    }
                    val pattern = (window["absent"] ?: window["count"] ?: window["exists"]).map()
                    val candidates = events.filter { matches(it, pattern, bound) }
                    withClue("matching event at a boundary has no cross-list ordering") {
                        candidates.none {
                            it.position.unorderedWith(start.position) || it.position.unorderedWith(end.position)
                        } shouldBe true
                    }
                    val found = candidates.filter { start.position.precedes(it.position) && it.position.precedes(end.position) }
                    withClue("matching events: $found") {
                        if (window["exists"] != null) {
                            found.shouldNotBeEmpty()
                        } else {
                            found.size shouldBe (window["exactly"] ?: 0)
                        }
                    }
                }
            }
        }
    }

    companion object {
        /** Run [check] on sibling contracts before collecting their named failures. */
        fun verifyAll(
            contracts: List<ProtocolContract>,
            messages: List<GREToClientMessage>,
            check: (ProtocolContract) -> Unit = { it.verify(messages) },
        ) {
            require(contracts.isNotEmpty()) { "no protocol contracts" }
            val results = contracts.map { contract -> contract.name to runCatching { check(contract) } }
            assertSoftly {
                for ((name, result) in results) {
                    withClue(name) { result.exceptionOrNull() shouldBe null }
                }
            }
        }

        fun files(): List<Path> =
            Files.list(AcceptancePaths.resolve("conformance/contracts")).use { paths ->
                paths.filter { it.toString().endsWith(".yaml") }.sorted().toList()
            }

        fun load(path: Path): ProtocolContract = parse(Files.readString(path))

        fun parse(text: String): ProtocolContract {
            val options = LoaderOptions().apply { isAllowDuplicateKeys = false }
            val root = Yaml(SafeConstructor(options)).load<Any?>(text).map()
            root.keysOnly("name", "scenario", "frames", "counts", "windows", "accepts")
            val scenario = root["scenario"].map()
            scenario.keysOnly("suite", "id")
            val ids = mutableSetOf<String>()
            val frames =
                root["frames"]
                    .list()
                    .map { raw ->
                        val frame = raw.map()
                        frame.keysOnly("id", "events")
                        frame.string("id")
                        frame["events"]
                            .list()
                            .map { rawEvent ->
                                val event = rawEvent.map()
                                event.keysOnly(
                                    "id",
                                    "type",
                                    "lane",
                                    "op",
                                    "keys",
                                    "fields",
                                    "present",
                                    "equals",
                                    "differs",
                                    "contains",
                                    "sameRow",
                                    "where",
                                )
                                validatePattern(event, ids)
                                require(ids.add(event.string("id"))) { "duplicate event id" }
                                event
                            }.also { require(it.isNotEmpty()) { "empty contract frame" } }
                    }.also { require(it.isNotEmpty()) { "empty contract" } }
            val counts =
                root["counts"]?.list()?.map { raw ->
                    val count = raw.map()
                    count.keysOnly("match", "exactly")
                    val pattern = count["match"].map()
                    pattern.keysOnly("type", "lane", "op", "keys", "fields", "present", "equals", "differs", "contains", "sameRow")
                    validatePattern(pattern, ids)
                    require(count["exactly"] is Int && (count["exactly"] as Int) >= 0) { "invalid exact count" }
                    count
                } ?: emptyList()
            val windows = root["windows"]?.list()?.map { it.map() } ?: emptyList()
            validateWindows(windows, frames.flatten())
            val accepts =
                root["accepts"]?.list()?.map { raw ->
                    val accept = raw.map()
                    accept.keysOnly("mutation", "reason")
                    require(accept.string("reason").isNotBlank()) { "accepted mutation needs a reason" }
                    accept.string("mutation").also { validateMutation(it, frames.flatten()) }
                } ?: emptyList()
            require(accepts.toSet().size == accepts.size) { "duplicate accepted mutation" }
            return ProtocolContract(
                root.string("name"),
                scenario.string("suite"),
                scenario.string("id"),
                frames,
                counts,
                windows,
                accepts.toSet(),
            )
        }
    }
}

private fun matches(
    event: ContractEvent,
    pattern: Map<String, Any?>,
    bound: Map<String, ContractEvent>,
): Boolean {
    if (!kindMatches(event, pattern) || pattern["present"]?.list()?.any { select(event.values, it as String) == null } == true) return false
    if (pattern["keys"] != null &&
        (event.values["keys"] as? List<*>)?.sortedBy { it.toString() } != pattern["keys"].list().sortedBy { it.toString() }
    ) {
        return false
    }
    pattern["sameRow"]?.let {
        val row = bound[it]?.values?.get("annotationId") ?: return false
        if (event.values["annotationId"] != row) return false
    }
    for ((selector, expected) in pattern["fields"]?.map().orEmpty()) {
        if (select(event.values, selector) != expected) return false
    }
    val equal =
        pattern["equals"]?.map().orEmpty().all { (selector, reference) ->
            referenced(reference as String, bound)?.let { select(event.values, selector) == it } == true
        }
    val different =
        pattern["differs"]?.map().orEmpty().all { (selector, reference) ->
            val value = select(event.values, selector)
            val other = referenced(reference as String, bound)
            value != null && other != null && value != other
        }
    val contained =
        pattern["contains"]?.map().orEmpty().all { (selector, reference) ->
            referenced(reference as String, bound)?.let { (select(event.values, selector) as? List<*>)?.contains(it) } == true
        }
    return equal && different && contained
}

private fun referenced(
    reference: String,
    bound: Map<String, ContractEvent>,
): Any? = bound[reference.substringBefore('.')]?.let { select(it.values, reference.substringAfter('.')) }

private fun kindMatches(
    event: ContractEvent,
    pattern: Map<String, Any?>,
): Boolean =
    event.type == pattern["type"] &&
        (pattern["lane"] == null || event.lane == pattern["lane"]) &&
        (pattern["op"] == null || event.op == pattern["op"])

private val segment = Regex("([A-Za-z][A-Za-z0-9_]*)(?:\\[(\\d+)])?")
private val promptTypes =
    setOf(
        "DeclareAttackersReq",
        "DeclareBlockersReq",
        "SelectTargetsReq",
        "OptionalActionMessage",
        "SelectNReq",
        "OrderReq",
        "PayCostsReq",
        "ActionsAvailableReq",
        "IntermissionReq",
        "MulliganReq",
        "GroupReq",
        "CastingTimeOptionsReq",
        "SearchReq",
        "NumericInputReq",
        "StringInputReq",
    )
private val enumSuffix = Regex("_[0-9a-f]{4}$")

/** Protobuf name-collision suffixes are build identifiers, not protocol names. */
internal fun AnnotationType.protocolName(): String = name.replace(enumSuffix, "")

private fun validateSelector(selector: String) {
    require(
        selector.substringBefore('.').substringBefore('[') in
            setOf("affectorId", "affectedIds", "annotationId", "gameStateId", "state", "details", "detailTypes", "raw"),
    ) {
        "unknown selector $selector"
    }
    require(selector.split('.').all { segment.matches(it) }) { "invalid selector $selector" }
    require('.' in selector || selector.substringBefore('[') !in setOf("state", "details", "detailTypes", "raw")) {
        "selector $selector names no field"
    }
    require(
        selector.split('.').all { part ->
            val index = segment.matchEntire(part)!!.groupValues[2]
            index.isEmpty() || index.toIntOrNull() != null
        },
    ) { "invalid selector index $selector" }
}

internal fun select(
    values: Map<String, Any?>,
    selector: String,
): Any? {
    var value: Any? = values
    for (part in selector.split('.')) {
        val match = segment.matchEntire(part)!!
        val key = match.groupValues[1]
        value =
            when (val current = value) {
                is Message -> {
                    val field = current.descriptorForType.fields.firstOrNull { it.jsonName == key } ?: return null
                    if (field.hasPresence() && !current.hasField(field)) return null
                    current.getField(field)
                }
                is Map<*, *> -> current[key]
                is List<*> -> if (key == "length") current.size else return null
                else -> return null
            }
        if (match.groupValues[2].isNotEmpty()) value = (value as? List<*>)?.getOrNull(match.groupValues[2].toInt()) ?: return null
    }
    return if (value is EnumValueDescriptor) value.name.replace(enumSuffix, "") else value
}

private fun validatePattern(
    pattern: Map<String, Any?>,
    ids: Set<String>,
) {
    val type = pattern.string("type")
    validateKind(type, pattern["lane"], pattern["op"])
    pattern["keys"]?.list()?.forEach { require(it is String) { "invalid detail key" } }
    pattern["present"]?.list()?.let(::validatePresence)
    pattern["sameRow"]?.let { require(it in ids) { "unknown row reference $it" } }
    pattern["where"]?.map()?.let { selection ->
        selection.keysOnly("fields", "equals")
        require(selection.isNotEmpty()) { "empty event selection" }
        validatePattern(selection + ("type" to type), ids)
    }
    for ((selector, value) in pattern["fields"]?.map().orEmpty()) {
        validateSelector(selector)
        require(
            value is String ||
                value is Int ||
                value is Boolean ||
                (value is List<*> && value.all { it is String || it is Int || it is Boolean }),
        ) {
            "invalid expected value for $selector"
        }
    }
    val references = listOf("equals", "differs", "contains").flatMap { pattern[it]?.map().orEmpty().toList() }
    for ((selector, reference) in references) {
        validateSelector(selector)
        require(reference is String && '.' in reference && reference.substringBefore('.') in ids) { "unknown event reference $reference" }
        validateSelector(reference.substringAfter('.'))
    }
}

private fun validateKind(
    type: String,
    lane: Any?,
    op: Any?,
) {
    require(
        type in promptTypes ||
            AnnotationType.entries.any { it.protocolName() == type } ||
            GameObjectType.entries.any { it.name == type } ||
            type == "Action",
    ) {
        "unsupported event type $type"
    }
    val lanes =
        when {
            type in promptTypes -> setOf("prompt")
            type == "Action" -> setOf("action")
            GameObjectType.entries.any { it.name == type } -> setOf("object")
            else -> setOf("transient", "persistent")
        }
    lane?.let { require(it in lanes) { "unsupported lane for $type" } }
    val operations =
        when {
            "object" in lanes -> setOf("create", "update")
            "action" in lanes -> setOf("offer")
            lane == "persistent" -> setOf("create", "update", "delete")
            else -> setOf("emit")
        }
    op?.let { require(it in operations) { "unsupported operation for $type" } }
}

private fun validatePresence(selectors: List<Any?>) {
    require(selectors.isNotEmpty()) { "empty presence assertion" }
    selectors.forEach {
        require(it is String) { "invalid presence selector" }
        validateSelector(it)
    }
}

/** Windows use strict event boundaries; the endpoint itself may retire a held row. */
private fun validateWindows(
    windows: List<Map<String, Any?>>,
    events: List<Map<String, Any?>>,
) {
    val ids = events.map { it.string("id") }
    val windowIds = mutableSetOf<String>()
    for (window in windows) {
        require(windowIds.add(window.string("id"))) { "duplicate window id" }
        val rowKey = listOf("holds", "retires").firstOrNull { window[it] != null }
        val endKey =
            when (rowKey) {
                "holds" -> "until"
                "retires" -> "at"
                else -> "before"
            }
        if (rowKey != null) {
            window.keysOnly("id", rowKey, endKey)
            val held = events.singleOrNull { it["id"] == window.string(rowKey) }
            require(held != null && held["lane"] == "persistent" && held["op"] in setOf("create", "update")) {
                "$rowKey requires an active persistent row"
            }
        } else {
            require(listOf("absent", "count", "exists").count { window[it] != null } == 1) { "window requires absent, count or exists" }
            if (window["absent"] != null) {
                window.keysOnly("id", "after", "before", "absent")
            } else if (window["exists"] != null) {
                window.keysOnly("id", "after", "before", "exists")
            } else {
                window.keysOnly("id", "after", "before", "count", "exactly")
                require(window["exactly"] is Int && (window["exactly"] as Int) >= 0) { "invalid window count" }
            }
            val pattern = (window["absent"] ?: window["count"] ?: window["exists"]).map()
            pattern.keysOnly("type", "lane", "op", "keys", "fields", "present", "equals", "differs", "contains", "sameRow")
            validatePattern(pattern, ids.toSet())
        }
        val start = window.string(rowKey ?: "after")
        val end = window.string(endKey)
        require(start in ids && end in ids && ids.indexOf(start) < ids.indexOf(end)) { "invalid window anchors" }
    }
}

private fun Any?.map(): Map<String, Any?> {
    require(this is Map<*, *> && keys.all { it is String }) { "expected string-keyed mapping" }
    @Suppress("UNCHECKED_CAST")
    return this as Map<String, Any?>
}

private fun Any?.list(): List<Any?> = this as? List<Any?> ?: error("expected list")

private fun Map<String, Any?>.string(key: String): String = this[key] as? String ?: error("$key must be a string")

private fun Map<String, Any?>.keysOnly(vararg allowed: String) {
    require(keys.all { it in allowed }) { "unknown fields: ${keys - allowed.toSet()}" }
    require(values.none { it == null }) { "explicit null fields are not allowed" }
}

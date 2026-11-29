package leyline.testkit

import com.google.protobuf.Descriptors.EnumValueDescriptor
import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Message
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/**
 * Generic rejection check over one scenario's emitted messages. Every bound event is
 * removed, and every field it pins is altered, at its wire location; the contract must
 * reject each result. Mutations listed under `accepts` must still be accepted, so a
 * stale exception fails as well. A presence assertion's field or detail is removed.
 * Altered integers become 0, or 1 when already 0;
 * enums take another value, strings gain a suffix, messages are cleared, and a pinned
 * `length` gains one repeated element.
 */
internal fun ProtocolContract.verifyRejectsMutations(messages: List<GREToClientMessage>) {
    val bound = bind(messages)
    val accepted =
        events
            .flatMap { pattern ->
                val event = bound.getValue(pattern["id"] as String)
                mutationNames(pattern).filter { mutation ->
                    val (kind, _, selector) = (mutation.split(' ') + listOf("")).take(3)
                    try {
                        verify(mutate(messages, event, kind, selector))
                        true
                    } catch (_: AssertionError) {
                        false
                    } catch (failure: RuntimeException) {
                        throw IllegalStateException("$name: cannot apply mutation $mutation", failure)
                    }
                }
            }.toSet()
    withClue("$name: accepted mutations must equal the contract's accepts list") { accepted shouldBe accepts }
}

/**
 * `drop <event>`, one `alter <event> <selector>` per field or identity the event pins, and one
 * `remove <event> <selector>` per presence assertion.
 */
internal fun mutationNames(pattern: Map<String, Any?>): List<String> {
    val id = pattern["id"] as String
    val pinned = (pattern["fields"] as? Map<*, *>).orEmpty().keys + (pattern["equals"] as? Map<*, *>).orEmpty().keys
    val present = (pattern["present"] as? List<*>).orEmpty()
    return listOf("drop $id") + pinned.map { "alter $id $it" }.distinct() + present.map { "remove $id $it" }
}

internal fun validateMutation(
    mutation: String,
    events: List<Map<String, Any?>>,
) {
    require(events.any { mutation in mutationNames(it) }) { "unknown accepted mutation $mutation" }
}

private fun mutate(
    messages: List<GREToClientMessage>,
    event: ContractEvent,
    kind: String,
    selector: String,
): List<GREToClientMessage> {
    val index = event.position.messageIndex
    if (kind == "drop") return messages.replacingAt(index, messages[index].without(event))
    val remove = kind == "remove"
    if (selector == "gameStateId" || selector.startsWith("state.")) {
        val state = if (messages[index].hasGameStateMessage()) listOf(Step("gameStateMessage", null)) else emptyList()
        val rest = if (selector == "gameStateId") listOf(Step("gameStateId", null)) else steps(selector.substringAfter('.'))
        return messages.replacingAt(index, messages[index].altered(state + rest, remove))
    }
    val (target, prefix) = location(messages, event)
    return messages.replacingAt(target, messages[target].altered(prefix + steps(event, selector, remove), remove))
}

/**
 * Wire path of the event's source object. A retired row is altered at its last emission,
 * which may be the deleting message itself: a GSM publishes rows before it deletes them.
 */
private fun location(
    messages: List<GREToClientMessage>,
    event: ContractEvent,
): Pair<Int, List<Step>> {
    val position = event.position
    val state = Step("gameStateMessage", null)
    return when (position.wireList) {
        "prompt" -> position.messageIndex to emptyList()
        "actions" -> position.messageIndex to listOf(Step("actionsAvailableReq", null), Step("actions", position.ordinal))
        "diffDeletedPersistentAnnotationIds" -> {
            val row = event.values["annotationId"]
            val last =
                (position.messageIndex downTo 0).firstOrNull { index ->
                    messages[index].gameStateMessage.persistentAnnotationsList.any { it.id == row }
                } ?: error("retired row $row has no emission")
            last to
                listOf(
                    state,
                    Step(
                        "persistentAnnotations",
                        messages[last].gameStateMessage.persistentAnnotationsList.indexOfFirst {
                            it.id ==
                                row
                        },
                    ),
                )
        }
        else -> position.messageIndex to listOf(state, Step(position.wireList, position.ordinal))
    }
}

/** Removing a detail drops its whole key-value pair. */
private fun steps(
    event: ContractEvent,
    selector: String,
    remove: Boolean,
): List<Step> {
    val parts = steps(selector)
    val head = parts.first()
    return when (head.name) {
        "raw" -> parts.drop(1)
        "annotationId" -> listOf(Step("id", null))
        "affectorId" -> listOf(Step(if (event.lane == "object") "instanceId" else "affectorId", null))
        "details", "detailTypes" -> {
            val annotation = event.values["raw"] as AnnotationInfo
            val key = parts[1]
            val index = annotation.detailsList.indexOfFirst { it.key == key.name }
            val value = if (head.name == "details") "value${annotation.getDetails(index).type.name}" else "type"
            if (remove) listOf(Step("details", index)) else listOf(Step("details", index), Step(value, key.index)) + parts.drop(2)
        }
        else -> parts
    }
}

private data class Step(
    val name: String,
    val index: Int?,
)

private val stepPattern = Regex("([A-Za-z][A-Za-z0-9_]*)(?:\\[(\\d+)])?")

private fun steps(selector: String): List<Step> =
    selector.split('.').map { part ->
        val match = stepPattern.matchEntire(part)!!
        Step(match.groupValues[1], match.groupValues[2].toIntOrNull())
    }

private fun GREToClientMessage.without(event: ContractEvent): GREToClientMessage {
    val position = event.position
    val builder = toBuilder()
    if (position.wireList == "prompt") {
        val field = descriptorForType.fields.single { it.jsonName == event.type.replaceFirstChar(Char::lowercaseChar) }
        return builder.clearField(field).build()
    }
    if (position.wireList == "actions") {
        return builder.setActionsAvailableReq(actionsAvailableReq.toBuilder().removeActions(position.ordinal)).build()
    }
    val state = gameStateMessage.toBuilder()
    when (position.wireList) {
        "gameObjects" -> state.removeGameObjects(position.ordinal)
        "diffDeletedPersistentAnnotationIds" -> {
            val ids = state.diffDeletedPersistentAnnotationIdsList.filterIndexed { index, _ -> index != position.ordinal }
            state.clearDiffDeletedPersistentAnnotationIds().addAllDiffDeletedPersistentAnnotationIds(ids)
        }
        "annotations" -> {
            val kept = state.getAnnotations(position.ordinal).withoutType(event.type)
            if (kept == null) state.removeAnnotations(position.ordinal) else state.setAnnotations(position.ordinal, kept)
        }
        "persistentAnnotations" -> {
            val kept = state.getPersistentAnnotations(position.ordinal).withoutType(event.type)
            if (kept ==
                null
            ) {
                state.removePersistentAnnotations(position.ordinal)
            } else {
                state.setPersistentAnnotations(position.ordinal, kept)
            }
        }
        else -> error("cannot drop ${position.wireList}")
    }
    return builder.setGameStateMessage(state).build()
}

/** One annotation carries one event per type, so dropping an event removes only its type. */
private fun AnnotationInfo.withoutType(type: String): AnnotationInfo? {
    val kept = typeList.filter { it.protocolName() != type }
    return if (kept.isEmpty()) null else toBuilder().clearType().addAllType(kept).build()
}

@Suppress("UNCHECKED_CAST")
/** With [remove], the last step's field, element or detail is removed instead of changed. */
private fun <T : Message> T.altered(
    path: List<Step>,
    remove: Boolean = false,
): T {
    val step = path.first()
    val rest = path.drop(1)
    val field =
        descriptorForType.fields.firstOrNull { it.jsonName == step.name }
            ?: error("no field ${step.name} in ${descriptorForType.fullName}")
    val builder = toBuilder()
    when {
        remove && rest.isEmpty() && field.isRepeated && step.index != null -> {
            builder.clearField(field)
            (0 until getRepeatedFieldCount(field)).filter { it != step.index }.forEach {
                builder.addRepeatedField(field, getRepeatedField(field, it))
            }
        }
        remove && rest.isEmpty() -> builder.clearField(field)
        rest.singleOrNull()?.name == "length" -> {
            val count = getRepeatedFieldCount(field)
            builder.addRepeatedField(field, if (count > 0) getRepeatedField(field, count - 1) else blank(builder, field))
        }
        field.isRepeated -> {
            val index = step.index ?: 0
            if (getRepeatedFieldCount(field) == 0) {
                builder.addRepeatedField(field, blank(builder, field))
            } else {
                val element = getRepeatedField(field, index)
                when {
                    rest.isNotEmpty() -> builder.setRepeatedField(field, index, (element as Message).altered(rest, remove))
                    element is Message -> {
                        builder.clearField(field)
                        (0 until getRepeatedFieldCount(field)).filter { it != index }.forEach {
                            builder.addRepeatedField(field, getRepeatedField(field, it))
                        }
                    }
                    else -> builder.setRepeatedField(field, index, changed(field, element))
                }
            }
        }
        rest.isNotEmpty() -> builder.setField(field, (getField(field) as Message).altered(rest, remove))
        field.javaType == FieldDescriptor.JavaType.MESSAGE -> builder.clearField(field)
        else -> builder.setField(field, changed(field, getField(field)))
    }
    return builder.build() as T
}

private fun blank(
    builder: Message.Builder,
    field: FieldDescriptor,
): Any =
    when (field.javaType) {
        FieldDescriptor.JavaType.MESSAGE -> builder.newBuilderForField(field).build()
        FieldDescriptor.JavaType.ENUM -> field.enumType.values.first()
        FieldDescriptor.JavaType.INT -> 0
        FieldDescriptor.JavaType.LONG -> 0L
        FieldDescriptor.JavaType.BOOLEAN -> false
        FieldDescriptor.JavaType.STRING -> ""
        else -> error("cannot add to ${field.fullName}")
    }

private fun changed(
    field: FieldDescriptor,
    value: Any,
): Any =
    when (value) {
        is Int -> if (value == 0) 1 else 0
        is Long -> if (value == 0L) 1L else 0L
        is Boolean -> !value
        is String -> "$value~"
        is Float -> value + 1
        is Double -> value + 1
        is EnumValueDescriptor -> value.type.values.first { it.number != value.number }
        else -> error("cannot alter ${field.fullName}")
    }

private fun List<GREToClientMessage>.replacingAt(
    index: Int,
    message: GREToClientMessage,
): List<GREToClientMessage> = toMutableList().also { it[index] = message }

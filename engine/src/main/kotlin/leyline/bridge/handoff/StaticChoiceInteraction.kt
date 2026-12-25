package leyline.bridge.handoff

import leyline.bridge.types.AskingAbility
import leyline.bridge.types.ForgeCardId
import wotc.mtgo.gre.external.messaging.Messages.StaticList

data class StaticChoiceOptionValue(
    val originalOptionIndex: Int,
    /** Enum value in the window's static list; null for a type that has none and can be offered only by label. */
    val protocolValue: Int?,
    val label: String? = null,
)

/** Immutable materialization input for one static enum SelectN window. */
data class StaticChoiceWindowValue(
    val kind: StaticChoiceKind,
    val staticList: StaticList?,
    val askingAbility: AskingAbility = AskingAbility.NoAbility,
    val options: List<StaticChoiceOptionValue>,
    val sourceForgeCardId: ForgeCardId?,
    val min: Int,
    val max: Int,
    val defaultOptionIndex: Int,
    val allowCancel: Boolean = false,
)

data class PublishedStaticChoiceInteraction(
    val interactionId: String,
    val gameStateId: Int,
    val kind: StaticChoiceKind,
)

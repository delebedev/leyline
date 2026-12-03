package leyline.testkit

import leyline.game.mapping.PromptIds
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GroupReq
import wotc.mtgo.gre.external.messaging.Messages.GroupSpecification
import wotc.mtgo.gre.external.messaging.Messages.GroupType
import wotc.mtgo.gre.external.messaging.Messages.GroupingContext
import wotc.mtgo.gre.external.messaging.Messages.SubZoneType
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/** A London mulligan split of [hand] that keeps all but [bottom] cards. */
fun londonMulligan(
    hand: List<Int>,
    bottom: Int,
): GREToClientMessage =
    GREToClientMessage
        .newBuilder()
        .setType(GREMessageType.GroupReq_695e)
        .setGroupReq(
            GroupReq
                .newBuilder()
                .addAllInstanceIds(hand)
                .addGroupSpecs(
                    GroupSpecification
                        .newBuilder()
                        .setLowerBound(hand.size - bottom)
                        .setUpperBound(hand.size - bottom)
                        .setZoneType(ZoneType.Hand)
                        .setSubZoneType(SubZoneType.Top),
                ).addGroupSpecs(
                    GroupSpecification
                        .newBuilder()
                        .setLowerBound(bottom)
                        .setUpperBound(bottom)
                        .setZoneType(ZoneType.Library)
                        .setSubZoneType(SubZoneType.Bottom),
                ).setGroupType(GroupType.Ordered)
                .setContext(GroupingContext.LondonMulligan),
        ).build()

/**
 * A piles split of [cards] under [promptId], named by [cardId] when given; the first pile is
 * face-down when [faceDownFirst].
 */
fun piles(
    cards: List<Int>,
    cardId: Int? = null,
    promptId: Int = PromptIds.GROUP_PILES_FACE_DOWN,
    faceDownFirst: Boolean = true,
): GREToClientMessage =
    GREToClientMessage
        .newBuilder()
        .setType(GREMessageType.GroupReq_695e)
        .apply { cardId?.let { setPrompt(leyline.game.bundle.promptWithCardId(promptId = promptId, cardId = it)) } }
        .setGroupReq(
            GroupReq
                .newBuilder()
                .addAllInstanceIds(cards)
                .addGroupSpecs(GroupSpecification.newBuilder().setUpperBound(Int.MAX_VALUE).setIsFacedown(faceDownFirst))
                .addGroupSpecs(GroupSpecification.newBuilder().setUpperBound(Int.MAX_VALUE))
                .setGroupType(GroupType.Arbitrary),
        ).build()

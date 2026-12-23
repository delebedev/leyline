package leyline.testkit

import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/** Messages as their cut committed them: the previous-state link is only filled in for a recipient at delivery. */
fun List<GREToClientMessage>.withoutStateLinks(): List<GREToClientMessage> =
    map { message ->
        if (!message.hasGameStateMessage()) return@map message
        message.toBuilder().apply { gameStateMessageBuilder.clearPrevGameStateId() }.build()
    }

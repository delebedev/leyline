package leyline.game.mapping

import leyline.game.snapshot.ForgeCounterSnapshot
import wotc.mtgo.gre.external.messaging.Messages.ForgeCounterInfo

internal fun ForgeCounterSnapshot.toProto(): ForgeCounterInfo =
    ForgeCounterInfo
        .newBuilder()
        .setKey(key)
        .setName(name)
        .setCount(count)
        .build()

package leyline.bridge.coord

import leyline.bridge.types.PrioritySignal

/** Dedicated feed notification consumed by the transport delivery observer. */
internal class MatchDeliverySignal {
    private val signal = PrioritySignal()

    fun signal() = signal.signal()

    fun await(timeoutMs: Long): Boolean = signal.awaitSignal(timeoutMs)
}

package leyline.native.matchdoor

import io.netty.channel.ChannelHandlerContext
import leyline.infra.MatchOutput
import wotc.mtgo.gre.external.messaging.Messages.MatchServiceToClientMessage
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.RejectedExecutionException

/**
 * Writes match output to the channel in call order, whichever thread calls.
 *
 * Netty performs an event-loop caller's write at once but queues any other thread's, so direct writes
 * could overtake older output. Every call goes through [pending], which only the event loop empties.
 * An event-loop caller empties it before returning: it may go on to wait for the engine, and the client
 * should not wait with it.
 */
internal class NettyMatchOutput(
    private val ctx: ChannelHandlerContext,
) : MatchOutput {
    private val pending = ConcurrentLinkedQueue<() -> Unit>()

    override fun send(message: MatchServiceToClientMessage) = enqueue { ctx.writeAndFlush(message) }

    override fun close() = enqueue { ctx.close() }

    private fun enqueue(operation: () -> Unit) {
        pending.add(operation)
        val loop = ctx.executor()
        if (loop.inEventLoop()) {
            drain()
            return
        }
        try {
            loop.execute(::drain)
        } catch (_: RejectedExecutionException) {
            // The event loop has stopped and its channel is gone. As with any failed write, the caller is not told.
            pending.clear()
        }
    }

    private fun drain() {
        while (true) {
            val operation = pending.poll() ?: return
            operation()
        }
    }
}

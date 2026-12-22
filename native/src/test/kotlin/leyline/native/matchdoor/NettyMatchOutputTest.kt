package leyline.native.matchdoor

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelOutboundHandlerAdapter
import io.netty.channel.ChannelPromise
import io.netty.channel.EventLoop
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.local.LocalChannel
import io.netty.channel.local.LocalIoHandler
import leyline.native.NativeTag
import wotc.mtgo.gre.external.messaging.Messages.MatchServiceToClientMessage
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class NettyMatchOutputTest :
    FunSpec({
        tags(NativeTag)

        /** An output on a one-thread event loop; [written] records request ids and `close` as they reach the channel. */
        class Fixture(
            failWriteOf: Int? = null,
        ) {
            val written = CopyOnWriteArrayList<String>()
            private val group = MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory())
            private val channel = LocalChannel()
            val loop: EventLoop
            val output: NettyMatchOutput

            init {
                group.register(channel).sync()
                loop = channel.eventLoop()
                channel.pipeline().addLast(
                    object : ChannelOutboundHandlerAdapter() {
                        override fun write(
                            ctx: ChannelHandlerContext,
                            msg: Any,
                            promise: ChannelPromise,
                        ) {
                            val id = (msg as MatchServiceToClientMessage).requestId
                            if (id == failWriteOf) throw IOException("write $id failed")
                            written += "$id"
                            promise.setSuccess()
                        }

                        override fun close(
                            ctx: ChannelHandlerContext,
                            promise: ChannelPromise,
                        ) {
                            written += "close"
                            ctx.close(promise)
                        }
                    },
                )
                channel.pipeline().addLast("handler", ChannelInboundHandlerAdapter())
                output = NettyMatchOutput(channel.pipeline().context("handler"))
            }

            fun send(id: Int) = output.send(MatchServiceToClientMessage.newBuilder().setRequestId(id).build())

            /** Runs [first] on another thread and then [second] on the event loop, which waits for [first] on a shared lock. */
            fun sendWhileLoopWaits(
                first: () -> Unit,
                second: () -> Unit,
            ) {
                val sessionLock = Any()
                val delivering = CountDownLatch(1)
                val clientMessageArrived = CountDownLatch(1)
                val delivery =
                    thread {
                        synchronized(sessionLock) {
                            delivering.countDown()
                            check(clientMessageArrived.await(5, TimeUnit.SECONDS))
                            first()
                        }
                    }
                check(delivering.await(5, TimeUnit.SECONDS))
                val reply =
                    loop.submit {
                        clientMessageArrived.countDown()
                        synchronized(sessionLock) { second() }
                    }
                delivery.join(5_000)
                reply.sync()
                loop.submit {}.sync()
            }

            fun stop() {
                group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync()
            }
        }

        fun fixture(
            failWriteOf: Int? = null,
            block: Fixture.() -> Unit,
        ) {
            val fixture = Fixture(failWriteOf)
            try {
                fixture.block()
            } finally {
                fixture.stop()
            }
        }

        test("a reply sent on the event loop does not overtake output another thread sent first") {
            fixture {
                sendWhileLoopWaits(
                    first = {
                        send(1)
                        send(2)
                    },
                    second = { send(3) },
                )
                written shouldContainExactly listOf("1", "2", "3")
            }
        }

        test("a close on the event loop follows output another thread sent first") {
            fixture {
                sendWhileLoopWaits(
                    first = {
                        send(1)
                        send(2)
                    },
                    second = { output.close() },
                )
                written shouldContainExactly listOf("1", "2", "close")
            }
        }

        test("a close from another thread follows its last message") {
            fixture {
                sendWhileLoopWaits(
                    first = {
                        send(1)
                        output.close()
                    },
                    second = {},
                )
                written shouldContainExactly listOf("1", "close")
            }
        }

        test("a message sent on the event loop is written before the event loop returns") {
            fixture {
                val writtenInside =
                    loop
                        .submit<List<String>> {
                            send(1)
                            written.toList()
                        }.sync()
                        .getNow()
                writtenInside shouldContainExactly listOf("1")
            }
        }

        test("a failed write does not hold back the messages behind it") {
            fixture(failWriteOf = 1) {
                sendWhileLoopWaits(first = { send(1) }, second = { send(2) })
                written shouldContainExactly listOf("2")
            }
        }

        test("sending after the event loop has stopped does not fail the caller") {
            val fixture = Fixture()
            fixture.stop()
            shouldNotThrowAny {
                fixture.send(1)
                fixture.output.close()
            }
        }
    })

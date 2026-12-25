package cz.pizavo.omnisign.plugins

import io.ktor.server.netty.NettyApplicationCall
import io.netty.channel.ChannelDuplexHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame
import io.netty.handler.codec.http2.Http2DataFrame
import io.netty.handler.codec.http2.Http2Error
import io.netty.handler.codec.http2.Http2StreamChannel

/**
 * Lets the body of an HTTP/2 request in only as fast as it is read.
 *
 * Ktor's engine queues every frame of a body for the reader without a limit, and Netty opens the client's flow-control
 * window again for each, whether anybody reads the body or not. A client may therefore send as much as it likes into
 * the server's memory: ahead of a reader that is slower than the network, or while the server works on the request and
 * reads no more of it.
 *
 * This handler stands in front of Ktor's in the pipeline of the request's stream. Once [MOST_WAITING_BYTES] wait for
 * the reader, it holds back the stream's requests for more, so Netty leaves the window shut until some of them have
 * been read. Ktor reads up to a mebibyte ahead of the reader, which comes on top.
 *
 * It also tells Ktor when the stream closes, which Ktor passes on to a reader only when the client resets the stream
 * itself: a reader would otherwise go on waiting for the rest of a body whose connection is gone.
 */
internal class Http2BodyGate : ChannelDuplexHandler() {

	/** How much of the body, as [weight] has it, waits for the reader. */
	private var waiting = 0

	/** Whether the stream asked for more of the body while too much of it was [waiting]. */
	private var heldBack = false

	override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
		if (msg !is Http2DataFrame) {
			ctx.fireChannelRead(msg)
			return
		}
		val weight = msg.weight()
		waiting += weight
		ctx.fireChannelRead(WaitingFrame(msg) { ctx.executor().execute { passed(ctx, weight) } })
	}

	override fun read(ctx: ChannelHandlerContext) {
		if (waiting < MOST_WAITING_BYTES) ctx.read() else heldBack = true
	}

	override fun channelInactive(ctx: ChannelHandlerContext) {
		ctx.fireChannelRead(DefaultHttp2ResetFrame(Http2Error.NO_ERROR))
		ctx.fireChannelInactive()
	}

	/**
	 * Note that frames of [weight] no longer wait, and ask for more of the body if that was held back. Netty writes the
	 * message that opens the client's window then, but does not always send it off itself.
	 */
	private fun passed(ctx: ChannelHandlerContext, weight: Int) {
		waiting -= weight
		if (heldBack && waiting < MOST_WAITING_BYTES) {
			heldBack = false
			ctx.read()
			ctx.flush()
		}
	}

	/** What the frame counts for: its bytes, and [FRAME_BYTES] for the objects around them, however few they are. */
	private fun Http2DataFrame.weight(): Int = content().readableBytes() + FRAME_BYTES

	/**
	 * [frame], which reports with [onPassed] when Ktor lets go of it, having handed its bytes to the reader.
	 *
	 * Netty hands on what [touch] returns, which therefore has to be this frame and not [frame].
	 */
	private class WaitingFrame(
		private val frame: Http2DataFrame,
		private val onPassed: () -> Unit,
	) : Http2DataFrame by frame {

		override fun release(): Boolean = frame.release().also { onPassed() }

		override fun touch(): Http2DataFrame = apply { frame.touch() }

		override fun touch(hint: Any?): Http2DataFrame = apply { frame.touch(hint) }

		override fun retain(): Http2DataFrame = apply { frame.retain() }

		override fun retain(increment: Int): Http2DataFrame = apply { frame.retain(increment) }
	}

	companion object {

		/** How much of a body waits for the reader at most, beside what is on its way when the window shuts. */
		private const val MOST_WAITING_BYTES = 64 * 1024

		/** About what a frame takes in memory beside its bytes. */
		private const val FRAME_BYTES = 256

		/** Let in the body of [call] only as fast as it is read, if [call] came over HTTP/2. */
		fun guard(call: NettyApplicationCall) {
			val context = call.context
			if (context.channel() !is Http2StreamChannel) return
			context.executor().execute {
				if (!context.isRemoved) context.pipeline().addBefore(context.name(), null, Http2BodyGate())
			}
		}
	}
}

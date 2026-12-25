package cz.pizavo.omnisign.plugins

import io.ktor.server.netty.NettyApplicationCall
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandler
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.handler.codec.http2.DefaultHttp2DataFrame
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame
import io.netty.handler.codec.http2.DefaultHttp2WindowUpdateFrame
import io.netty.handler.codec.http2.Http2DataFrame
import io.netty.handler.codec.http2.Http2Error
import io.netty.handler.codec.http2.Http2HeadersFrame
import io.netty.handler.codec.http2.Http2StreamChannel
import io.netty.handler.codec.http2.Http2StreamChannelOption
import io.netty.util.AttributeKey

/**
 * Lets the body of an HTTP/2 request in only as fast as it is read, and keeps nothing else that comes with it.
 *
 * Ktor's engine queues every frame of a body for the reader without a limit, and Netty opens the client's flow-control
 * window again for each, whether anybody reads the body or not. A client may therefore send as much as it likes into
 * the server's memory: ahead of a reader that is slower than the network, or while the server works on the request and
 * reads no more of it.
 *
 * This handler stands in front of Ktor's in the pipeline of the request's stream and opens the window itself, for a
 * piece of the body once Ktor has let go of it. No more than the window of 64 KiB therefore waits here, which all
 * requests of a connection share. Ktor reads up to a mebibyte ahead of the reader, which comes on top.
 *
 * The stream goes on reading meanwhile. If it did not, Netty would queue its frames, and the window covers only those
 * of the body: a client could send any number of others, which are now dropped as they come. What waits of the body is
 * kept in one buffer, since a client may also send it in frames of a single byte, each of which would take some hundred
 * bytes and hold on to the network buffer it came in.
 *
 * It also sees to it that every body ends. Ktor tells a reader when the client resets the stream, but not when the
 * connection goes, and it takes the trailers that a client may send behind a body for the head of another request.
 * Either way the reader would go on waiting for the rest.
 */
internal class Http2BodyGate : ChannelInboundHandlerAdapter() {

	/** What has arrived of the body since Ktor was handed the last piece. */
	private var waiting = Unpooled.buffer()

	/** Whether the last frame of the body has arrived, and Ktor does not know yet. */
	private var ended = false

	/** Whether Ktor still holds the last piece, because its reader has not taken what came before. */
	private var pieceHeld = false

	/** Take the window over from Netty, once Netty has opened it again for what arrived before this handler. */
	override fun handlerAdded(ctx: ChannelHandlerContext) {
		ctx.read()
		ctx.flush()
		ctx.channel().config().setOption(Http2StreamChannelOption.AUTO_STREAM_FLOW_CONTROL, false)
	}

	/** Keep what comes of the body, whose end trailers are too, and hand on everything else. */
	override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
		when (msg) {
			is Http2DataFrame -> {
				val padding = msg.initialFlowControlledBytes() - msg.content().readableBytes()
				waiting.writeBytes(msg.content())
				ended = msg.isEndStream
				msg.release()
				openWindow(ctx, padding)
				handOn(ctx)
			}

			is Http2HeadersFrame -> {
				ended = true
				handOn(ctx)
			}

			else -> ctx.fireChannelRead(msg)
		}
	}

	/** Hand on what still waits, which nothing can follow, and then that the stream has closed. */
	override fun channelInactive(ctx: ChannelHandlerContext) {
		pieceHeld = false
		handOn(ctx)
		ctx.fireChannelRead(DefaultHttp2ResetFrame(Http2Error.NO_ERROR))
		ctx.fireChannelInactive()
	}

	/** Hand all that waits to Ktor as one piece, unless it still holds the last one. */
	private fun handOn(ctx: ChannelHandlerContext) {
		if (pieceHeld || !waiting.isReadable && !ended) return
		val size = waiting.readableBytes()
		val piece = DefaultHttp2DataFrame(waiting, ended)
		waiting = Unpooled.buffer()
		ended = false
		pieceHeld = true
		ctx.fireChannelRead(Piece(piece) { ctx.executor().execute { passed(ctx, size) } })
	}

	/** Let the client send as much again as the [size] bytes of the piece that Ktor has let go of. */
	private fun passed(ctx: ChannelHandlerContext, size: Int) {
		pieceHeld = false
		if (ctx.isRemoved) return
		openWindow(ctx, size)
		handOn(ctx)
	}

	/** Let the client send [size] bytes more. */
	private fun openWindow(ctx: ChannelHandlerContext, size: Int) {
		if (size > 0) ctx.writeAndFlush(DefaultHttp2WindowUpdateFrame(size))
	}

	/**
	 * [frame], which reports with [onPassed] when Ktor lets go of it, having handed its bytes to the reader.
	 *
	 * Netty hands on what [touch] returns, which therefore has to be this frame and not [frame].
	 */
	private class Piece(
		private val frame: Http2DataFrame,
		private val onPassed: () -> Unit,
	) : Http2DataFrame by frame {

		override fun release(): Boolean = frame.release().also { gone -> if (gone) onPassed() }

		override fun touch(): Http2DataFrame = apply { frame.touch() }

		override fun touch(hint: Any?): Http2DataFrame = apply { frame.touch(hint) }

		override fun retain(): Http2DataFrame = apply { frame.retain() }

		override fun retain(increment: Int): Http2DataFrame = apply { frame.retain(increment) }
	}

	companion object {

		/** Where Ktor keeps the call of a stream, to which it gives whatever comes on that stream. */
		private val CURRENT_CALL = AttributeKey.valueOf<NettyApplicationCall>("ktor.ApplicationCall")

		/** Let in the body of [call] only as fast as it is read, if [call] came over HTTP/2. */
		fun guard(call: NettyApplicationCall) {
			val context = call.context
			if (context.channel() !is Http2StreamChannel) return
			context.executor().execute {
				if (!context.isRemoved) context.pipeline().addBefore(context.name(), null, Http2BodyGate())
				call.endBodyIfForgotten()
			}
		}

		/**
		 * End the body of this call behind what has arrived of it, if its trailers came or its connection went before
		 * the gate stood. Ktor then has the trailers for the call of the stream, or has let go of this one.
		 */
		private fun NettyApplicationCall.endBodyIfForgotten() {
			val current = context.channel().attr(CURRENT_CALL)
			val forgotten = current.get()?.let { it !== this } ?: context.isRemoved
			if (!forgotten) return
			current.set(this)
			(context.handler() as ChannelInboundHandler)
				.channelRead(context, DefaultHttp2ResetFrame(Http2Error.NO_ERROR))
		}
	}
}

package cz.pizavo.omnisign.plugins

import io.netty.buffer.ByteBufInputStream
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelPromise
import io.netty.handler.codec.http.DefaultHttpResponse
import io.netty.handler.codec.http.FullHttpResponse
import io.netty.handler.codec.http.HttpChunkedInput
import io.netty.handler.stream.ChunkedStream
import io.netty.handler.stream.ChunkedWriteHandler

/**
 * Sends a large HTTP/1.1 answer in pieces of [PIECE_BYTES], each once the client has taken most of those before it.
 *
 * Ktor writes an answer that it has as a whole, such as a signed document, to the connection in one go. The
 * connection's time limit for a write ([configureUnreadAnswers]) then covers the document from its first byte to its
 * last, so that a client with a slow line does not get it, and TLS encrypts all of it at once, which takes its size in
 * memory once more. In pieces, the limit covers one piece at a time. The answer stays the same to the client, its
 * `Content-Length` included. Over HTTP/2 Ktor writes such an answer in pieces itself.
 *
 * One stands in the pipeline of each HTTP/1.1 connection, and keeps the answers to requests that follow each other in
 * their order.
 */
internal class PiecewiseAnswers : ChunkedWriteHandler() {

	/** Take [msg] apart if it is a large answer, whose [promise] then holds for its last piece. */
	override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
		if (msg !is FullHttpResponse || msg.content().readableBytes() <= PIECE_BYTES) {
			super.write(ctx, msg, promise)
			return
		}
		val head = DefaultHttpResponse(msg.protocolVersion(), msg.status(), msg.headers())
		val body = ChunkedStream(ByteBufInputStream(msg.content(), true), PIECE_BYTES)
		super.write(ctx, head, ctx.newPromise())
		super.write(ctx, HttpChunkedInput(body), promise)
	}

	private companion object {

		/** Size of a piece, of which up to two are on their way at a time. */
		const val PIECE_BYTES = 32 * 1024
	}
}

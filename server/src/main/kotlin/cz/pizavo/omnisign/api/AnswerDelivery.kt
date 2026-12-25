package cz.pizavo.omnisign.api

import io.ktor.server.application.ApplicationCall
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.util.AttributeKey
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelOutboundHandlerAdapter
import io.netty.channel.ChannelPromise
import io.netty.handler.codec.http.LastHttpContent
import io.netty.handler.codec.http2.Http2DataFrame
import io.netty.handler.codec.http2.Http2HeadersFrame
import kotlinx.coroutines.Job

/**
 * Tells when the answer to [call] has gone out in full.
 *
 * To Ktor a call is answered once its answer has been handed to Netty, which then sends it as fast as the client takes
 * it. Until the last byte of it is on its way, the answer takes memory, and ending the request's stream or connection
 * would cut it off.
 *
 * [watch] puts it into the pipeline of the call's stream, or over HTTP/1.1 of its connection, in front of Ktor's own
 * handler, so that everything Ktor writes passes through it. An HTTP/1.1 connection may carry several requests at a
 * time, whose answers follow each other, so the head Ktor made for this call tells its answer from the others.
 *
 * @param call The call whose answer it follows.
 */
internal class AnswerDelivery private constructor(
	private val call: NettyApplicationCall,
) : ChannelOutboundHandlerAdapter() {

	private val end = Job()

	/** Whether the head of the answer has been written, and its end has not. */
	private var underWay = false

	/** Completes once the answer has gone out in full, or no more of it can, as its stream or connection has closed. */
	val ended: Job
		get() = end

	/** Hand [msg] on, and leave the pipeline when the last piece of the answer has been sent. */
	override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
		if (!underWay) underWay = msg === runCatching { call.response.responseMessage }.getOrNull()
		if (underWay && msg.endsAnswer()) {
			underWay = false
			promise.addListener { if (!ctx.isRemoved) ctx.pipeline().remove(this) }
		}
		ctx.write(msg, promise)
	}

	/** Netty also takes the handlers out of the pipeline of a stream or connection that has closed. */
	override fun handlerRemoved(ctx: ChannelHandlerContext) {
		end.complete()
	}

	/** Whether this is the last message of an answer. */
	private fun Any.endsAnswer(): Boolean = when (this) {
		is LastHttpContent -> true
		is Http2DataFrame -> isEndStream
		is Http2HeadersFrame -> isEndStream
		else -> false
	}

	companion object {

		private val KEY = AttributeKey<AnswerDelivery>("AnswerDelivery")

		/** The one that follows the answer to [call], or `null` when none does. */
		fun of(call: ApplicationCall): AnswerDelivery? = call.attributes.getOrNull(KEY)

		/** Follow the answer to [call], which must not have been answered yet. */
		fun watch(call: NettyApplicationCall): AnswerDelivery {
			val delivery = AnswerDelivery(call)
			call.attributes.put(KEY, delivery)
			val context = call.context
			context.executor().execute {
				if (context.isRemoved) {
					delivery.end.complete()
				} else {
					context.pipeline().addBefore(context.name(), null, delivery)
				}
			}
			return delivery
		}
	}
}

package cz.pizavo.omnisign.plugins

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.util.pipeline.PipelinePhase
import io.netty.channel.ChannelHandlerContext
import io.netty.handler.codec.http2.Http2StreamChannel
import io.netty.handler.timeout.WriteTimeoutHandler
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * How long a client may take for the next 64 KiB of an answer. That is the rule for uploads too: a minute of patience,
 * and about 1 KiB a second.
 */
private val ANSWER_PATIENCE = 1.minutes

/**
 * Give up an answer whose client does not take it, so that it does not stay in memory for as long as the client likes.
 *
 * An answer is sent as fast as the client takes it. Every piece of it, 64 KiB at most, has to be on its way within
 * [patience]. A client that is only slow therefore gets even a large document, and one that has stopped reading loses
 * its HTTP/2 stream, which lets the other requests of the connection be, or its HTTP/1.1 connection.
 *
 * Ktor's engine limits an HTTP/1.1 write to ten seconds, the whole answer when it is written in one go, and an HTTP/2
 * one not at all. This replaces the first limit, together with [PiecewiseAnswers], and sets the second. Netty's
 * [WriteTimeoutHandler] does the counting over either.
 *
 * @param patience How long a client may take for each piece of an answer.
 */
fun Application.configureUnreadAnswers(patience: Duration = ANSWER_PATIENCE) {
	val outermost = PipelinePhase("UnreadAnswers")
	insertPhaseBefore(ApplicationCallPipeline.Setup, outermost)
	intercept(outermost) {
		val context = (call as? NettyApplicationCall)?.context ?: return@intercept
		context.executor().execute {
			if (!context.isRemoved) context.limitWrites(patience)
		}
	}
}

/**
 * Let no write take longer than [patience], on this HTTP/2 stream, or on this HTTP/1.1 connection unless an earlier
 * request of it has seen to that.
 *
 * The HTTP/1.1 answers are taken apart before their pieces are timed, and after the handler of this request that
 * follows its answer ([AnswerDelivery][cz.pizavo.omnisign.api.AnswerDelivery]) has seen them whole.
 */
private fun ChannelHandlerContext.limitWrites(patience: Duration) {
	val limit = WriteTimeoutHandler(patience.inWholeMilliseconds, TimeUnit.MILLISECONDS)
	if (channel() is Http2StreamChannel) {
		pipeline().addFirst(limit)
	} else if (pipeline().get(PiecewiseAnswers::class.java) == null) {
		pipeline().replace(WriteTimeoutHandler::class.java, null, limit)
		pipeline().addAfter(pipeline().context(limit).name(), null, PiecewiseAnswers())
	}
}

package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.api.AnswerDelivery
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.engine.handleFailure
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.util.pipeline.PipelinePhase
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.discard
import io.netty.channel.ChannelFutureListener
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame
import io.netty.handler.codec.http2.Http2Error
import io.netty.handler.codec.http2.Http2StreamChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

private val logger = KotlinLogging.logger {}

/**
 * How long a client may go on sending a body once its request has been answered. A client that sends its whole document
 * before it looks at the answer needs this long: ten minutes are enough for 500 MB over a line of 7 Mbit/s.
 */
private val UNREAD_BODY_LIMIT = 10.minutes

/**
 * Keep no more of any request's body in memory than its reader is about to read, and once the request has been
 * answered, discard whatever is left of it, whoever gave the answer: a route, the status pages, authentication, a rate
 * limit, CORS, or Ktor itself when there is no such route.
 *
 * An answer that does not depend on the body, such as a refusal, often comes while the body is still on its way, and
 * a client may send all of it before it looks at the answer. Over HTTP/1.1 Ktor's engine reads the rest and throws it
 * away, since the connection serves no other request before. Over HTTP/2 the engine leaves the rest where it is and
 * takes in all that comes after it, until the connection closes. This interceptor discards it over either, and while
 * the request is worked on, [Http2BodyGate] keeps an HTTP/2 client from sending more than is read.
 *
 * It ends a request whose client goes on sending for [limit] after the answer: an HTTP/2 stream with a reset that
 * carries no error, which lets the other requests of the connection be, and an HTTP/1.1 request with its connection.
 * It waits for the answer to go out first ([AnswerDelivery]), so the client can still read it.
 *
 * It surrounds all other plugins, and so has to be installed before those that add phases of their own ahead of
 * [ApplicationCallPipeline.Setup], as the status pages do. An exception that none of them has answered is answered
 * here as the engine would do it, which only gets the exception once the body has been discarded.
 *
 * @param limit How long after the answer the rest of a body may take to arrive.
 */
fun Application.configureUnreadBodies(limit: Duration = UNREAD_BODY_LIMIT) {
	val outermost = PipelinePhase("UnreadBodies")
	insertPhaseBefore(ApplicationCallPipeline.Setup, outermost)
	intercept(outermost) {
		val nettyCall = call as? NettyApplicationCall ?: return@intercept
		val body = nettyCall.request.receiveChannel()
		if (body.isClosedForRead) return@intercept
		val answer = AnswerDelivery.watch(nettyCall)
		Http2BodyGate.guard(nettyCall)
		try {
			proceed()
		} catch (cause: Throwable) {
			handleFailure(call, cause)
		}
		nettyCall.discardRest(body, answer, limit)
	}
}

/**
 * Read [body] to its end and keep nothing of it. If it has not ended [limit] from now, end the request as soon as its
 * [answer] has gone out, and wait for the body no longer: Ktor may have lost sight of it, and then nothing ends it.
 *
 * A body that fails, for instance because the client is gone, has ended just as well: the request has its answer.
 */
private suspend fun NettyApplicationCall.discardRest(body: ByteReadChannel, answer: AnswerDelivery, limit: Duration) {
	if (body.isClosedForRead) return
	coroutineScope {
		val discarding = launch {
			try {
				body.discard()
			} catch (e: Exception) {
				logger.debug { "The rest of a request's body did not arrive: $e" }
			}
		}
		if (withTimeoutOrNull(limit) { discarding.join() } == null) {
			answer.ended.join()
			logger.debug { "Ending a request whose body goes on $limit after the answer" }
			end()
			discarding.cancel()
		}
	}
}

/**
 * End this request, whose answer has gone out: over HTTP/2 its stream, with a reset that tells the client that nothing
 * more of the body is wanted and that nothing went wrong (RFC 9113, section 8.1), and over HTTP/1.1 its connection.
 */
private fun NettyApplicationCall.end() {
	if (context.channel() is Http2StreamChannel) {
		context.writeAndFlush(DefaultHttp2ResetFrame(Http2Error.NO_ERROR)).addListener(ChannelFutureListener.CLOSE)
	} else {
		context.close()
	}
}
